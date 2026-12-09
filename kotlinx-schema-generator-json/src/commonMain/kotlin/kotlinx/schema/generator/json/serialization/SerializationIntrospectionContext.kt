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
import kotlinx.serialization.SerialName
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
     * Descriptor that inserted each [typeRefCache] entry.
     *
     * [SerialDescriptor.equals] compares property types but not property names, so two distinct
     * classes sharing a serial name and property types map to the same cache key; the recorded
     * owner lets [ensureCacheHitIsSameShape] detect that a hit belongs to a different class.
     */
    private val typeRefCacheOwners: MutableMap<SerialDescriptor, SerialDescriptor> = mutableMapOf()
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
            ensureCacheHitIsSameShape(type)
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
            if (!nullable) cacheRef(type, ref)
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
        if (!nullable) cacheRef(descriptor, ref)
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
        if (!nullable) cacheRef(descriptor, effectiveRef)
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
        if (!nullable) cacheRef(descriptor, ref)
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
        if (!nullable) cacheRef(descriptor, ref)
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
        if (!nullable) cacheRef(descriptor, ref)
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
        if (!nullable) cacheRef(descriptor, ref)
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
        if (!nullable) cacheRef(descriptor, ref)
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
     * The owner is reserved in [nodeIdOwners] before [nodeBuilder] runs, so a colliding type
     * that is reachable from the owner's properties registers while the owner's node is still
     * being built and cannot take over the ID mid-build.
     *
     * When the colliding node has an identical shape, the existing definition describes both
     * types equally well, so generation continues with the already-registered node.
     *
     * @throws IllegalStateException if [id] is already claimed by another descriptor and
     * the schemas differ
     */
    private fun registerNode(
        descriptor: SerialDescriptor,
        id: TypeId,
        nodeBuilder: () -> TypeNode,
    ): Boolean {
        val existingOwner = nodeIdOwners[id]
        if (existingOwner != null && existingOwner !== descriptor) {
            return handleDuplicateRegistration(descriptor, id, nodeBuilder, existingOwner)
        }
        nodeIdOwners[id] = descriptor
        return withCycleDetection(descriptor, id, nodeBuilder)
    }

    /**
     * Resolves a registration attempt for [id] that is already claimed by [owner].
     *
     * While the owner's node is still being built there is nothing to compare against, so the
     * colliding descriptors are compared structurally instead. Once the owner's node exists, the
     * candidate is built under the visiting set — which turns recursive references into
     * `TypeRef.Ref` leaves instead of unbounded recursion — and compared node against node.
     */
    private fun handleDuplicateRegistration(
        descriptor: SerialDescriptor,
        id: TypeId,
        nodeBuilder: () -> TypeNode,
        owner: SerialDescriptor,
    ): Boolean {
        if (descriptor in visitingTypes) return false

        if (id !in nodes) {
            if (!descriptor.equivalentIgnoringNullabilityMarker(owner)) {
                error(
                    duplicateDefinitionIdMessage(
                        id = id,
                        existingShape = shapeSummary(owner),
                        duplicateShape = shapeSummary(descriptor),
                        declaresCustomSerialName = owner.declaresCustomSerialName() || descriptor.declaresCustomSerialName(),
                    ),
                )
            }
            return false
        }

        val existing = nodes.getValue(id)
        visitingTypes += descriptor
        try {
            val candidate = nodeBuilder()
            if (candidate.withoutNullabilityMarker() != existing.withoutNullabilityMarker()) {
                error(
                    duplicateDefinitionIdMessage(
                        id = id,
                        existingShape = shapeSummary(existing),
                        duplicateShape = shapeSummary(candidate),
                        declaresCustomSerialName = owner.declaresCustomSerialName() || descriptor.declaresCustomSerialName(),
                    ),
                )
            }
        } finally {
            visitingTypes -= descriptor
        }
        return false
    }

    /**
     * Guards a [typeRefCache] hit against a false match: [SerialDescriptor.equals] compares
     * property types but not property names, so a class that shares a serial name and property
     * types with the cached descriptor resolves to the same key. When the hit was inserted by a
     * structurally different descriptor, the same duplicate-ID rules as [registerNode] apply.
     *
     * @throws IllegalStateException if the hit belongs to another descriptor with a different shape
     */
    private fun ensureCacheHitIsSameShape(descriptor: SerialDescriptor) {
        val insertedBy = typeRefCacheOwners[descriptor] ?: return
        if (insertedBy === descriptor || descriptor.equivalentIgnoringNullabilityMarker(insertedBy)) return

        error(
            duplicateDefinitionIdMessage(
                id = descriptorId(descriptor),
                existingShape = shapeSummary(insertedBy),
                duplicateShape = shapeSummary(descriptor),
                declaresCustomSerialName = insertedBy.declaresCustomSerialName() || descriptor.declaresCustomSerialName(),
            ),
        )
    }

    private fun SerialDescriptor.declaresCustomSerialName(): Boolean = annotations.any { it is SerialName }

    /**
     * Describes the schema-visible shape of [descriptor]: property names with property types for
     * classes, entry names for enums, subtype names for polymorphic hierarchies. Property names
     * and types are what tells two same-named colliding types apart, since [SerialDescriptor.equals]
     * ignores them.
     */
    private fun shapeSummary(descriptor: SerialDescriptor): String =
        when (descriptor.kind) {
            is SerialKind.ENUM -> descriptor.elementNames().joinToString(prefix = "entries [", postfix = "]")
            is StructureKind.CLASS, is StructureKind.OBJECT ->
                (0 until descriptor.elementsCount).joinToString(prefix = "properties [", postfix = "]") { index ->
                    val name = descriptor.getElementName(index)
                    descriptor.propertyTypeLabel(index)?.let { "$name: $it" } ?: name
                }
            else -> descriptor.unwrapSerialName().removeSuffix("?")
        }

    private fun shapeSummary(node: TypeNode): String =
        when (node) {
            is ObjectNode -> node.properties.joinToString(prefix = "properties [", postfix = "]") { property ->
                property.type.typeLabel()?.let { "${property.name}: $it" } ?: property.name
            }
            is EnumNode -> node.entries.joinToString(prefix = "entries [", postfix = "]")
            is PolymorphicNode -> node.subtypes.joinToString(prefix = "subtypes [", postfix = "]") { it.id.value }
            else -> displayName(node)
        }

    /**
     * Short schema type label for inlined property types; null for referenced definitions, whose
     * identity is already conveyed by the definition ID.
     */
    private fun TypeRef.typeLabel(): String? {
        val inlineNode = (this as? TypeRef.Inline)?.node ?: return null
        return when (inlineNode) {
            is PrimitiveNode -> when (inlineNode.kind) {
                PrimitiveKind.STRING -> "string"
                PrimitiveKind.BOOLEAN -> "boolean"
                PrimitiveKind.INT -> "integer"
                PrimitiveKind.LONG -> "integer"
                PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> "number"
            }
            is ListNode -> "array"
            is MapNode -> "object"
            else -> null
        }
    }

    private fun SerialDescriptor.propertyTypeLabel(index: Int): String? {
        val element = getElementDescriptor(index)
        return when (element.kind) {
            is SerialPrimitiveKind.STRING, is SerialPrimitiveKind.CHAR -> "string"
            is SerialPrimitiveKind.BOOLEAN -> "boolean"
            is SerialPrimitiveKind.BYTE, is SerialPrimitiveKind.SHORT, is SerialPrimitiveKind.INT,
            is SerialPrimitiveKind.LONG,
            -> "integer"
            is SerialPrimitiveKind.FLOAT, is SerialPrimitiveKind.DOUBLE -> "number"
            is StructureKind.LIST -> "array"
            is StructureKind.MAP -> "object"
            else -> null
        }
    }

    private fun duplicateDefinitionIdMessage(
        id: TypeId,
        existingShape: String,
        duplicateShape: String,
        declaresCustomSerialName: Boolean,
    ): String {
        val advice =
            if (declaresCustomSerialName) {
                "Use distinct @SerialName values so that every type gets its own definition."
            } else {
                "The colliding serial name comes from the class declaration, so @SerialName does not help here: " +
                    "type arguments cannot be given their own @SerialName, and the only way out is " +
                    "a hand-written serializer per instantiation of the generic serializer."
            }
        return "Duplicate definition ID '${id.value}': two types produce different schemas under the same " +
            "definition ID (existing: $existingShape; duplicate: $duplicateShape). " +
            "kotlinx.serialization only requires serial names to be unique within a single polymorphic " +
            "hierarchy, but a JSON Schema definition must be unique per schema. $advice"
    }

    /**
     * Structural descriptor comparison that — unlike [SerialDescriptor.equals] — also compares
     * property names, optionality and property nullability, which together decide the emitted
     * schema. The trailing `?` nullability marker on the top-level serial names is ignored so
     * that `Foo` and `Foo?` keep sharing their definition; nested elements compare raw serial
     * names, where the marker distinguishes `Foo` from `Foo?` properties.
     *
     * [comparisons] is a set of in-flight pairs keyed by identity; a recursive descriptor cuts
     * the comparison there instead of recursing forever.
     */
    private fun SerialDescriptor.equivalentIgnoringNullabilityMarker(other: SerialDescriptor): Boolean {
        if (unwrapSerialName().removeSuffix("?") != other.unwrapSerialName().removeSuffix("?")) return false
        return equivalentTo(other, mutableListOf())
    }

    private fun SerialDescriptor.equivalentTo(
        other: SerialDescriptor,
        comparisons: MutableList<Pair<SerialDescriptor, SerialDescriptor>>,
    ): Boolean {
        if (this === other) return true
        if (comparisons.any { it.first === this && it.second === other }) return true
        comparisons += this to other

        if (kind != other.kind) return false
        if (elementsCount != other.elementsCount) return false

        for (index in 0 until elementsCount) {
            if (getElementName(index) != other.getElementName(index)) return false
            if (isElementOptional(index) != other.isElementOptional(index)) return false

            val leftElement = getElementDescriptor(index)
            val rightElement = other.getElementDescriptor(index)
            if (leftElement.serialName != rightElement.serialName) return false
            if (!leftElement.equivalentTo(rightElement, comparisons)) return false
        }
        return true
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

    /**
     * Caches [ref] under [descriptor] together with the inserting descriptor, so that later
     * hits can be checked for false matches; see [ensureCacheHitIsSameShape].
     */
    private fun cacheRef(descriptor: SerialDescriptor, ref: TypeRef) {
        typeRefCache[descriptor] = ref
        typeRefCacheOwners[descriptor] = descriptor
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
