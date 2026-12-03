package kotlinx.schema.generator.json.serialization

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

    //endregion

    private val generator = SerializationClassJsonSchemaGenerator()

    @Test
    fun `Duplicate SerialName across sealed hierarchies fails fast instead of silently losing a subtype`() {
        val exception = assertFailsWith<IllegalStateException> {
            generator.generateSchemaString(Root.serializer().descriptor)
        }

        assertContains(exception.message ?: "", "Duplicate definition ID")
        assertContains(exception.message ?: "", "item")
    }

    @Test
    fun `Generic serializers with different type arguments sharing a serial name fail fast`() {
        val exception = assertFailsWith<IllegalStateException> {
            generator.generateSchemaString(GenericSample.serializer().descriptor)
        }

        assertContains(exception.message ?: "", "Duplicate definition ID")
        assertContains(exception.message ?: "", "OutputField")
    }
}
