package kotlinx.schema.generator.json.serialization

import kotlinx.schema.generator.core.ir.AnyNode
import kotlinx.schema.generator.core.ir.BaseIntrospectionContext
import kotlinx.schema.generator.core.ir.Discriminator
import kotlinx.schema.generator.core.ir.EnumNode
import kotlinx.schema.generator.core.ir.ListNode
import kotlinx.schema.generator.core.ir.MapNode
import kotlinx.schema.generator.core.ir.ObjectNode
import kotlinx.schema.generator.core.ir.PolymorphicNode
import kotlinx.schema.generator.core.ir.PrimitiveKind
import kotlinx.schema.generator.core.ir.PrimitiveNode
import kotlinx.schema.generator.core.ir.Property
import kotlinx.schema.generator.core.ir.SubtypeRef
import kotlinx.schema.generator.core.ir.TypeId
import kotlinx.schema.generator.core.ir.TypeNode
import kotlinx.schema.generator.core.ir.TypeRef
import kotlinx.schema.generator.json.SerialSchemaIgnore
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.modules.SerializersModuleCollector
import kotlin.reflect.KClass
import kotlinx.serialization.descriptors.PrimitiveKind as SerialPrimitiveKind

/**
 * Context for introspecting kotlinx.serialization descriptors into Schema IR.
 *
 * Extends [BaseIntrospectionContext] to leverage shared state management
 * (discovered nodes, visiting set for cycle detection, type reference cache).
 *
 * @property json The [Json] configuration used to extract discriminator settings for polymorphic types
 */
internal class SerializationIntrospectionContext(
    private val json: Json,
    private val config: SerializationClassSchemaIntrospector.Config,
) : BaseIntrospectionContext<SerialDescriptor>() {
    /**
     * Descriptors that own each registered [TypeId]; see [registerNode].
     */
    private val nodeIdOwners: MutableMap<TypeId, SerialDescriptor> = mutableMapOf()
    /**
     * Converts a [SerialDescriptor] to a [TypeRef].
     * This is the main entry point for type conversion.
     *
     * Handles:
     * - Nullability from descriptor.isNullable
     * - Primitives (inlined)
     * - Collections (List, Map) (inlined)
     * - Enums (referenced via TypeId)
     * - Objects/Classes (referenced via TypeId)
     * - Polymorphic types (referenced via TypeId)
     */
    override fun toRef(type: SerialDescriptor): TypeRef {
        // Check cache first
        typeRefCache[type]?.let { cachedRef ->
            return if (type.isNullable && !cachedRef.nullable) {
                cachedRef.withNullable(true)
            } else {
                cachedRef
            }
        }

        val nullable = type.isNullable

        // Any value (kotlin.Any, JSON element types, …) — emit empty schema {}
        if (type.serialName.removeSuffix("?") in ANY_SERIAL_NAMES) {
            return TypeRef.Inline(AnyNode(), nullable)
        }

        // Try primitives first (always inlined)
        primitiveFor(type)?.let { primitiveNode ->
            val ref = TypeRef.Inline(primitiveNode, nullable)
            if (!nullable) typeRefCache[type] = ref
            return ref
        }

        // Handle different kinds
        return when (type.kind) {
            is SerialKind.ENUM -> {
                handleEnumType(type, nullable)
            }

            is StructureKind.CLASS, StructureKind.OBJECT -> {
                if (type.isInline) {
                    handleInlineValueClass(type, nullable)
                } else {
                    handleObjectType(type, nullable)
                }
            }

            is StructureKind.MAP -> {
                handleMapType(type, nullable)
            }

            is StructureKind.LIST -> {
                handleListType(type, nullable)
            }

            is PolymorphicKind -> {
                handlePolymorphicType(type, nullable)
            }

            else -> {
                // Fallback: treat unknown kinds as empty objects
                handleUnknownType(type, nullable)
            }
        }
    }

    /**
     * Maps a kotlinx.serialization [SerialDescriptor] with primitive kind to a [PrimitiveNode].
     * Returns null if the descriptor is not a primitive.
     */
    private fun primitiveFor(descriptor: SerialDescriptor): PrimitiveNode? =
        unsignedPrimitiveFor(descriptor.serialName.removeSuffix("?"))
            ?: when (descriptor.kind) {
                SerialPrimitiveKind.STRING -> {
                    PrimitiveNode(PrimitiveKind.STRING)
                }

                SerialPrimitiveKind.BOOLEAN -> {
                    PrimitiveNode(PrimitiveKind.BOOLEAN)
                }

                SerialPrimitiveKind.BYTE, SerialPrimitiveKind.SHORT, SerialPrimitiveKind.INT -> {
                    PrimitiveNode(PrimitiveKind.INT)
                }

                SerialPrimitiveKind.LONG -> {
                    PrimitiveNode(PrimitiveKind.LONG)
                }

                SerialPrimitiveKind.FLOAT -> {
                    PrimitiveNode(PrimitiveKind.FLOAT)
                }

                SerialPrimitiveKind.DOUBLE -> {
                    PrimitiveNode(PrimitiveKind.DOUBLE)
                }

                SerialPrimitiveKind.CHAR -> {
                    PrimitiveNode(PrimitiveKind.STRING)
                }

                else -> {
                    null
                }
            }

    private fun unsignedPrimitiveFor(serialName: String): PrimitiveNode? =
        when (serialName) {
            "kotlin.UByte", "kotlin.UShort", "kotlin.UInt" -> PrimitiveNode(PrimitiveKind.INT, unsigned = true)
            "kotlin.ULong" -> PrimitiveNode(PrimitiveKind.LONG, unsigned = true)
            else -> null
        }

    /**
     * Handles enum types by creating an [EnumNode] with entries extracted from descriptor elements.
     */
    private fun handleEnumType(
        descriptor: SerialDescriptor,
        nullable: Boolean,
    ): TypeRef {
        val id = descriptorId(descriptor)

        registerNode(descriptor, id) {
            val entries = (0 until descriptor.elementsCount).map { descriptor.getElementName(it) }
            EnumNode(
                name = descriptor.serialName,
                entries = entries,
                description = extractDescription(descriptor),
            )
        }

        val ref = TypeRef.Ref(id, nullable)
        if (!nullable) typeRefCache[descriptor] = ref
        return ref
    }

    /**
     * Handles inline value classes by delegating to the inner element's type.
     *
     * Inline value classes serialize as their inner value (e.g. `14.5` instead of
     * `{"gramsPerDeciliter": 14.5}`), so the schema must reflect the inner type.
     *
     * If the inline class has a **class-level** description annotation, it is propagated to the
     * flattened primitive node so that it appears in the generated schema. Annotations on the
     * inner `value` property are not used.
     */
    private fun handleInlineValueClass(
        descriptor: SerialDescriptor,
        nullable: Boolean,
    ): TypeRef {
        require(descriptor.elementsCount == 1) { "Inline value class descriptor must have exactly one element" }
        val innerRef = toRef(descriptor.getElementDescriptor(0))
        val description = extractDescription(descriptor)
        val effectiveRef =
            if (innerRef is TypeRef.Inline && innerRef.node is PrimitiveNode) {
                if (description != null) {
                    TypeRef.Inline(
                        (innerRef.node as PrimitiveNode).copy(description = description),
                        innerRef.nullable,
                    )
                } else {
                    innerRef
                }
            } else {
                innerRef
            }
        if (!nullable) typeRefCache[descriptor] = effectiveRef
        return if (nullable && !effectiveRef.nullable) effectiveRef.withNullable(true) else effectiveRef
    }

    /**
     * Handles object/class types by creating an [ObjectNode] with properties.
     */
    private fun handleObjectType(
        descriptor: SerialDescriptor,
        nullable: Boolean,
    ): TypeRef {
        val id = descriptorId(descriptor)

        registerNode(descriptor, id) {
            val properties = mutableListOf<Property>()
            val required = mutableSetOf<String>()

            for (i in 0 until descriptor.elementsCount) {
                val name = descriptor.getElementName(i)
                val elementDescriptor = descriptor.getElementDescriptor(i)
                val elementDescription = extractElementDescription(descriptor, i)
                val typeRef = toRef(elementDescriptor)
                val hasDefault = descriptor.isElementOptional(i)

                if (!hasDefault) {
                    required.add(name)
                }

                properties.add(
                    Property(
                        name = name,
                        type = typeRef,
                        description = elementDescription,
                        hasDefaultValue = hasDefault,
                    ),
                )
            }

            ObjectNode(
                name = descriptor.serialName,
                properties = properties,
                required = required,
                description = extractDescription(descriptor),
            )
        }

        val ref = TypeRef.Ref(id, nullable)
        if (!nullable) typeRefCache[descriptor] = ref
        return ref
    }

    /**
     * Handles list types by creating an inline [ListNode].
     */
    private fun handleListType(
        descriptor: SerialDescriptor,
        nullable: Boolean,
    ): TypeRef {
        val elementDescriptor = descriptor.getElementDescriptor(0)
        val elementRef = toRef(elementDescriptor)
        val node = ListNode(element = elementRef)
        val ref = TypeRef.Inline(node, nullable)
        if (!nullable) typeRefCache[descriptor] = ref
        return ref
    }

    /**
     * Handles map types by creating an inline [MapNode].
     */
    private fun handleMapType(
        descriptor: SerialDescriptor,
        nullable: Boolean,
    ): TypeRef {
        val keyDescriptor = descriptor.getElementDescriptor(0)
        val valueDescriptor = descriptor.getElementDescriptor(1)
        val keyRef = toRef(keyDescriptor)
        val valueRef = toRef(valueDescriptor)
        val node = MapNode(key = keyRef, value = valueRef)
        val ref = TypeRef.Inline(node, nullable)
        if (!nullable) typeRefCache[descriptor] = ref
        return ref
    }

    /**
     * Handles polymorphic types (sealed and open) by creating a [PolymorphicNode].
     *
     * For sealed classes, subtypes are extracted from the descriptor structure.
     * For open polymorphic types, subtypes are resolved from the
     * [SerializersModule][kotlinx.serialization.modules.SerializersModule] registered in the [Json] instance.
     */
    private fun handlePolymorphicType(
        descriptor: SerialDescriptor,
        nullable: Boolean,
    ): TypeRef {
        val id = descriptorId(descriptor)

        registerNode(descriptor, id) {
            // Extract subtypes from the nested structure, excluding @SerialSchemaIgnore-annotated ones
            val subtypeDescriptors =
                extractPolymorphicSubtypes(descriptor)
                    .filter { subtype -> !subtype.isSchemaIgnored() }
            val subtypes =
                subtypeDescriptors
                    .sortedBy { it.serialName }
                    .map { SubtypeRef(TypeId(it.serialName)) }

            // Get discriminator configuration from Json or JsonClassDiscriminator annotation
            val discriminatorName = descriptor.polymorphicDiscriminatorName()

            val discriminator =
                Discriminator(
                    name = discriminatorName,
                    mapping = null, // Mapping is typically derived from serialName
                )

            // Create the polymorphic node
            val node =
                PolymorphicNode(
                    baseName = descriptor.serialName,
                    subtypes = subtypes,
                    discriminator = discriminator,
                    description = extractDescription(descriptor),
                )

            // Recursively process each subtype to discover their ObjectNodes
            subtypeDescriptors.forEach { toRef(it) }

            node
        }

        val ref = TypeRef.Ref(id, nullable)
        if (!nullable) typeRefCache[descriptor] = ref
        return ref
    }

    /**
     * Extracts subtype descriptors from a polymorphic descriptor.
     *
     * For sealed classes (`PolymorphicKind.SEALED`), subtypes are embedded in the descriptor:
     * ```
     * SerialDescriptor (PolymorphicKind.SEALED)
     *   ├─ element[0] → "klass" discriminator descriptor
     *   └─ element[1] → "value" descriptor containing subtypes
     *        └─ elements → [subtype1, subtype2, ...]
     * ```
     *
     * For open polymorphism (`PolymorphicKind.OPEN`), subtypes are resolved from the
     * [SerializersModule][kotlinx.serialization.modules.SerializersModule] registered in the [Json] instance.
     */
    private fun extractPolymorphicSubtypes(descriptor: SerialDescriptor): List<SerialDescriptor> =
        when (descriptor.kind) {
            is PolymorphicKind.SEALED -> extractSealedSubtypes(descriptor)
            is PolymorphicKind.OPEN -> extractOpenSubtypes(descriptor)
            else -> error("Expected polymorphic descriptor, got ${descriptor.kind}")
        }

    private fun extractSealedSubtypes(descriptor: SerialDescriptor): List<SerialDescriptor> {
        // The compiler emits sealed classes as a ['type', 'value'] wrapper with subtypes under 'value'.
        // Any other SEALED shape is a hand-written serializer we can't map to a discriminated `oneOf`.
        require(descriptor.isStandardSealedWrapper()) {
            "Cannot derive a polymorphic schema for sealed descriptor '${descriptor.serialName}': " +
                "not the standard ['type', 'value'] wrapper (elements: ${descriptor.elementNames()})."
        }

        val valueDescriptor = descriptor.getElementDescriptor(1)
        return (0 until valueDescriptor.elementsCount).map { valueDescriptor.getElementDescriptor(it) }
    }

    /** The compiler's sealed wrapper: element[0] `type` (discriminator) + element[1] `value`. */
    private fun SerialDescriptor.isStandardSealedWrapper(): Boolean =
        elementsCount >= 2 && getElementName(0) == "type" && getElementName(1) == "value"

    private fun SerialDescriptor.elementNames(): List<String> =
        (0 until elementsCount).map { getElementName(it) }

    /**
     * Extracts subtype descriptors for open polymorphic types by querying the
     * [SerializersModule][kotlinx.serialization.modules.SerializersModule].
     *
     * Iterates all polymorphic registrations in the module and collects descriptors
     * whose base class matches the given [descriptor]'s serial name.
     *
     * @throws IllegalStateException if no subtypes are registered for this base type
     */
    private fun extractOpenSubtypes(descriptor: SerialDescriptor): List<SerialDescriptor> {
        val baseSerialName = descriptor.serialName
        val subtypeDescriptors = mutableListOf<SerialDescriptor>()
        val baseClassSerialNames = mutableMapOf<KClass<*>, String>()

        json.serializersModule.dumpTo(
            object : SerializersModuleCollector {
                override fun <T : Any> contextual(
                    kClass: KClass<T>,
                    provider: (typeArgumentsSerializers: List<KSerializer<*>>) -> KSerializer<*>,
                ) = Unit

                override fun <Base : Any, Sub : Base> polymorphic(
                    baseClass: KClass<Base>,
                    actualClass: KClass<Sub>,
                    actualSerializer: KSerializer<Sub>,
                ) {
                    val cachedName =
                        baseClassSerialNames.getOrPut(baseClass) {
                            kotlinx.serialization
                                .PolymorphicSerializer(baseClass)
                                .descriptor.serialName
                        }
                    if (cachedName == baseSerialName) {
                        subtypeDescriptors.add(actualSerializer.descriptor)
                    }
                }

                override fun <Base : Any> polymorphicDefaultSerializer(
                    baseClass: KClass<Base>,
                    defaultSerializerProvider: (value: Base) -> kotlinx.serialization.SerializationStrategy<Base>?,
                ) = Unit

                override fun <Base : Any> polymorphicDefaultDeserializer(
                    baseClass: KClass<Base>,
                    defaultDeserializerProvider: (
                        className: String?,
                    ) -> kotlinx.serialization.DeserializationStrategy<Base>?,
                ) = Unit
            },
        )

        check(subtypeDescriptors.isNotEmpty()) {
            "No subtypes registered in SerializersModule for open polymorphic type '$baseSerialName'. " +
                "Register subtypes via polymorphic(Base::class) { subclass(Sub::class) } in the module."
        }

        return subtypeDescriptors
    }

    /**
     * Handles unknown types by creating an empty [ObjectNode].
     */
    private fun handleUnknownType(
        descriptor: SerialDescriptor,
        nullable: Boolean,
    ): TypeRef {
        val id = descriptorId(descriptor)

        registerNode(descriptor, id) {
            ObjectNode(
                name = descriptor.serialName,
                properties = emptyList(),
                required = emptySet(),
                description = extractDescription(descriptor),
            )
        }

        val ref = TypeRef.Ref(id, nullable)
        if (!nullable) typeRefCache[descriptor] = ref
        return ref
    }

    /**
     * Creates a [TypeId] from a [SerialDescriptor] using its serialName.
     *
     * For open polymorphic descriptors, unwraps the `kotlinx.serialization.Polymorphic<Name>`
     * wrapper to extract the inner type name.
     */
    private fun descriptorId(descriptor: SerialDescriptor): TypeId =
        TypeId(descriptor.unwrapSerialName().removeSuffix("?"))

    /**
     * Registers a node under [id], failing fast when a different type maps to a definition ID
     * that is already taken by a node with a different shape.
     *
     * Serial names (and therefore definition IDs) are only unique within one polymorphic
     * hierarchy: two unrelated classes may share a `@SerialName`, and generic serializers
     * for different type arguments share the base serial name. Both then resolve to the same
     * [TypeId], and without a check the second node would be silently dropped from the graph,
     * producing a schema where the lost type is described by the first type's definition.
     *
     * When the colliding node has an identical shape, the existing definition describes both
     * types equally well, so generation continues with the already-registered node.
     *
     * @throws IllegalStateException if [id] is already registered for another descriptor and
     * the schemas differ
     */
    private fun registerNode(
        descriptor: SerialDescriptor,
        id: TypeId,
        nodeBuilder: () -> TypeNode,
    ): Boolean {
        val existingOwner = nodeIdOwners[id]
        if (existingOwner != null && existingOwner !== descriptor) {
            val candidate = nodeBuilder()
            val existing = nodes.getValue(id)
            if (candidate.withoutNullabilityMarker() != existing.withoutNullabilityMarker()) {
                error(
                    "Duplicate definition ID '${id.value}': types '${displayName(existing)}' and " +
                        "'${descriptor.serialName}' produce different schemas under the same ID. " +
                        "kotlinx.serialization only requires serial names to be unique within a single " +
                        "polymorphic hierarchy, but a JSON Schema definition must be unique per schema. " +
                        "Use distinct @SerialName values so that every type gets its own definition.",
                )
            }
            return false
        }
        return withCycleDetection(descriptor, id, nodeBuilder).also { registered ->
            if (registered) nodeIdOwners[id] = descriptor
        }
    }

    /**
     * A nullable descriptor serializes identically to its non-nullable counterpart except that its
     * serial name (and therefore the node's name) carries a trailing `?`, while the [TypeId] strips
     * it. Both variants must keep resolving to the same definition, so the marker is ignored when
     * comparing colliding nodes.
     */
    private fun TypeNode.withoutNullabilityMarker(): TypeNode =
        when (this) {
            is ObjectNode -> if (name.endsWith("?")) copy(name = name.removeSuffix("?")) else this
            is EnumNode -> if (name.endsWith("?")) copy(name = name.removeSuffix("?")) else this
            is PolymorphicNode -> if (baseName.endsWith("?")) copy(baseName = baseName.removeSuffix("?")) else this
            else -> this
        }

    private fun displayName(node: TypeNode): String =
        when (node) {
            is EnumNode -> node.name
            is ObjectNode -> node.name
            is PolymorphicNode -> node.baseName
            else -> node.toString()
        }

    private companion object {
        /**
         * Serial names mapped to [AnyNode] (empty schema `{}`): `kotlin.Any`/`java.lang.Object` and the
         * kotlinx.serialization.json "any value" types. `JsonObject`/`JsonArray` are intentionally
         * excluded — their MAP/LIST handlers already emit precise `object`/`array` schemas.
         */
        val ANY_SERIAL_NAMES = setOf(
            "kotlin.Any",
            "java.lang.Object",
            "kotlinx.serialization.json.JsonElement",
            "kotlinx.serialization.json.JsonPrimitive",
            "kotlinx.serialization.json.JsonNull",
        )
    }

    /**
     * Checks whether the descriptor's class-level annotations include a recognized ignore marker.
     *
     * Note: Only recognizes [SerialSchemaIgnore] directly. Custom ignore annotations
     * registered via `kotlinx-schema.properties` are not checked here because
     * `Annotation::class.simpleName` is unreliable in Kotlin common code.
     */
    private fun SerialDescriptor.isSchemaIgnored(): Boolean = annotations.any { it is SerialSchemaIgnore }

    /**
     * Extracts description from a list of type annotations.
     */
    private fun extractDescription(descriptor: SerialDescriptor): String? =
        config.descriptionExtractor.extract(descriptor.annotations)

    /**
     * Extracts description from a list of element annotations.
     */
    private fun extractElementDescription(
        descriptor: SerialDescriptor,
        index: Int,
    ): String? = config.descriptionExtractor.extract(descriptor.getElementAnnotations(index))

    private fun SerialDescriptor.polymorphicDiscriminatorName(): String =
        annotations
            .filterIsInstance<JsonClassDiscriminator>()
            .firstOrNull()
            ?.discriminator ?: json.configuration.classDiscriminator

    /**
     * Returns a new [TypeRef] with the specified nullable flag.
     */
    private fun TypeRef.withNullable(nullable: Boolean): TypeRef =
        when (this) {
            is TypeRef.Inline -> copy(nullable = nullable)
            is TypeRef.Ref -> copy(nullable = nullable)
        }
}
