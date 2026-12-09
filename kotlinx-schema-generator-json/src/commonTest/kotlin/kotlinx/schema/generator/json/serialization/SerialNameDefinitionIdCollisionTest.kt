package kotlinx.schema.generator.json.serialization

import io.kotest.assertions.json.shouldEqualJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

class SerialNameDefinitionIdCollisionTest {
    //region Test models

    @Serializable
    sealed class Shape {
        @Serializable
        @SerialName("item")
        data class Item(val radius: Double) : Shape()
    }

    @Serializable
    sealed class Event {
        @Serializable
        @SerialName("item")
        data class Item(val name: String, val count: Int) : Event()
    }

    @Serializable
    data class Root(val shape: Shape, val event: Event)

    @Serializable
    data class OutputField<T>(val value: T)

    @Serializable
    data class GenericSample(
        val stringField: OutputField<String>,
        val integerField: OutputField<Int>,
    )

    @Serializable
    @SerialName("tree")
    private data class TreeNode(
        val value: Int,
        val left: TreeNode?,
        val right: TreeNode?,
    )

    @Serializable
    @SerialName("TreeHolder")
    private data class TreeHolder(
        val root: TreeNode,
        val other: TreeNode?,
    )

    @Serializable
    @SerialName("same")
    private data class SameShapeA(val x: Int)

    @Serializable
    @SerialName("same")
    private data class SameShapeB(val x: Int)

    @Serializable
    @SerialName("SharedShapeRoot")
    private data class SharedShapeRoot(val first: SameShapeA, val second: SameShapeB)

    @Serializable
    @SerialName("foo")
    private data class NullableFoo(val x: Int)

    @Serializable
    @SerialName("NullableVariantRoot")
    private data class NullableVariantRoot(val foo: NullableFoo, val nullableFoo: NullableFoo?)

    @Serializable
    @SerialName("dup")
    private data class ReachableAlpha(val x: Int)

    @Serializable
    @SerialName("dup")
    private data class ReachableBeta(val alpha: ReachableAlpha)

    @Serializable
    @SerialName("ReachabilityRoot")
    private data class ReachabilityRoot(val beta: ReachableBeta, val alpha: ReachableAlpha)

    @Serializable
    @SerialName("dup")
    private data class SamePropsA(val x: Int)

    @Serializable
    @SerialName("dup")
    private data class SamePropsB(val y: Int)

    @Serializable
    @SerialName("SamePropsRoot")
    private data class SamePropsRoot(val first: SamePropsA, val second: SamePropsB)

    //endregion

    private val generator = SerializationClassJsonSchemaGenerator()

    @Test
    fun `Duplicate SerialName across sealed hierarchies fails fast instead of silently losing a subtype`() {
        val exception = assertFailsWith<IllegalStateException> {
            generator.generateSchemaString(Root.serializer().descriptor)
        }

        assertContains(exception.message ?: "", "Duplicate definition ID")
        assertContains(exception.message ?: "", "item")
        assertContains(exception.message ?: "", "properties [radius: number]")
        assertContains(exception.message ?: "", "properties [name: string, count: integer]")
    }

    @Test
    fun `Generic serializers with different type arguments sharing a serial name fail fast`() {
        val exception = assertFailsWith<IllegalStateException> {
            generator.generateSchemaString(GenericSample.serializer().descriptor)
        }

        assertContains(exception.message ?: "", "Duplicate definition ID")
        assertContains(exception.message ?: "", "OutputField")
        assertContains(exception.message ?: "", "hand-written serializer per instantiation")
        assertContains(exception.message ?: "", "properties [value: string]")
        assertContains(exception.message ?: "", "properties [value: integer]")
    }

    @Test
    fun `Identical shapes sharing a SerialName keep sharing one definition`() {
        val schema = generator.generateSchemaString(SharedShapeRoot.serializer().descriptor)

        schema shouldEqualJson
            // language=JSON
            $$"""
            {
              "$schema": "https://json-schema.org/draft/2020-12/schema",
              "$id": "SharedShapeRoot",
              "type": "object",
              "properties": {
                "first": { "$ref": "#/$defs/same" },
                "second": { "$ref": "#/$defs/same" }
              },
              "additionalProperties": false,
              "required": ["first", "second"],
              "$defs": {
                "same": {
                  "type": "object",
                  "properties": { "x": { "type": "integer" } },
                  "additionalProperties": false,
                  "required": ["x"]
                }
              }
            }
            """
    }

    @Test
    fun `Nullable variant of a type keeps sharing one definition`() {
        val schema = generator.generateSchemaString(NullableVariantRoot.serializer().descriptor)

        schema shouldEqualJson
            // language=JSON
            $$"""
            {
              "$schema": "https://json-schema.org/draft/2020-12/schema",
              "$id": "NullableVariantRoot",
              "type": "object",
              "properties": {
                "foo": { "$ref": "#/$defs/foo" },
                "nullableFoo": {
                  "oneOf": [
                    { "type": "null" },
                    { "$ref": "#/$defs/foo" }
                  ]
                }
              },
              "additionalProperties": false,
              "required": ["foo", "nullableFoo"],
              "$defs": {
                "foo": {
                  "type": "object",
                  "properties": { "x": { "type": "integer" } },
                  "additionalProperties": false,
                  "required": ["x"]
                }
              }
            }
            """
    }

    @Test
    fun `Recursive type with two nullable children generates without stack overflow`() {
        val schema = generator.generateSchemaString(TreeHolder.serializer().descriptor)

        schema shouldEqualJson
            // language=JSON
            $$"""
            {
              "$schema": "https://json-schema.org/draft/2020-12/schema",
              "$id": "TreeHolder",
              "type": "object",
              "properties": {
                "root": { "$ref": "#/$defs/tree" },
                "other": {
                  "oneOf": [
                    { "type": "null" },
                    { "$ref": "#/$defs/tree" }
                  ]
                }
              },
              "additionalProperties": false,
              "required": ["root", "other"],
              "$defs": {
                "tree": {
                  "type": "object",
                  "properties": {
                    "value": { "type": "integer" },
                    "left": {
                      "oneOf": [
                        { "type": "null" },
                        { "$ref": "#/$defs/tree" }
                      ]
                    },
                    "right": {
                      "oneOf": [
                        { "type": "null" },
                        { "$ref": "#/$defs/tree" }
                      ]
                    }
                  },
                  "additionalProperties": false,
                  "required": ["value", "left", "right"]
                }
              }
            }
            """
    }

    @Test
    fun `Colliding type reachable from the other type's properties fails fast`() {
        val exception = assertFailsWith<IllegalStateException> {
            generator.generateSchemaString(ReachabilityRoot.serializer().descriptor)
        }

        assertContains(exception.message ?: "", "Duplicate definition ID")
        assertContains(exception.message ?: "", "dup")
        assertContains(exception.message ?: "", "properties [x: integer]")
        assertContains(exception.message ?: "", "properties [alpha]")
    }

    @Test
    fun `Colliding types with same property types but different property names fail fast`() {
        val exception = assertFailsWith<IllegalStateException> {
            generator.generateSchemaString(SamePropsRoot.serializer().descriptor)
        }

        assertContains(exception.message ?: "", "Duplicate definition ID")
        assertContains(exception.message ?: "", "dup")
        assertContains(exception.message ?: "", "properties [x: integer]")
        assertContains(exception.message ?: "", "properties [y: integer]")
    }
}
