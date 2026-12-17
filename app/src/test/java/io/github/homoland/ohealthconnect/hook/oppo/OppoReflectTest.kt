package io.github.homoland.ohealthconnect.hook.oppo

import org.junit.Assert.assertEquals
import org.junit.Test

class OppoReflectTest {
    private class ConstructorLessFixture private constructor() {
        var a: String? = null
        var b: String? = null
        var c: Int = 0
    }

    @Test
    fun allocateInstance_instantiatesClassWithoutAccessibleConstructorAndSetsFields() {
        val instance = OppoReflect.allocateInstance(ConstructorLessFixture::class.java)
        OppoReflect.set(instance, "a", "Life Fitness 跑步机 (00:94)")
        OppoReflect.set(instance, "b", "02:AA:BB:CC:00:94")
        OppoReflect.set(instance, "c", 10)

        assertEquals("Life Fitness 跑步机 (00:94)", OppoReflect.readFieldString(instance, "a"))
        assertEquals("02:AA:BB:CC:00:94", OppoReflect.readFieldString(instance, "b"))
        assertEquals(10, OppoReflect.readField(instance, "c"))
    }

    private class MethodAndFieldFixture {
        var recordedId: String = ""
        val shadow = "from-field"

        fun shadow() {
            // 0-arg void method must not shadow field read
        }

        fun setId(value: String) {
            recordedId = value
        }

        fun acceptPrimitives(b: Byte, s: Short, c: Char): String = "$b:$s:$c"
    }

    @Test
    fun readIgnoresVoidMethod_callHandlesByteShortChar_andSetUsesRootLocale() {
        val fixture = MethodAndFieldFixture()
        assertEquals("from-field", OppoReflect.read(fixture, "shadow"))
        assertEquals("1:2:Z", OppoReflect.call(fixture, "acceptPrimitives", 1.toByte(), 2.toShort(), 'Z'))

        val prevLocale = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
            OppoReflect.set(fixture, "id", "turkish-ok")
            assertEquals("turkish-ok", fixture.recordedId)
        } finally {
            java.util.Locale.setDefault(prevLocale)
        }
    }

    private open class BaseOverloadFixture {
        @Suppress("UNUSED_PARAMETER")
        open fun pick(value: Any?): String = "base-object"

        @Suppress("UNUSED_PARAMETER")
        fun widen(value: Long): String = "long:$value"
    }

    private class SubOverloadFixture : BaseOverloadFixture() {
        override fun pick(value: Any?): String = "sub-object"

        @Suppress("UNUSED_PARAMETER")
        fun pick(value: CharSequence?): String = "charseq"

        @Suppress("UNUSED_PARAMETER")
        fun pick(value: String?): String = "string"

        @Suppress("UNUSED_PARAMETER")
        fun pickNum(value: Int): String = "int:$value"

        @Suppress("UNUSED_PARAMETER")
        fun pickNum(value: Long): String = "long:$value"

        @Suppress("UNUSED_PARAMETER")
        fun pickNum(value: Number): String = "number:$value"

        companion object {
            @JvmStatic
            @Suppress("UNUSED_PARAMETER")
            fun staticPick(value: Any?): String = "static-object"

            @JvmStatic
            @Suppress("UNUSED_PARAMETER")
            fun staticPick(value: String?): String = "static-string"
        }
    }

    @Test
    fun callAndCallStaticResolveMostSpecificOverloadAndPrimitiveWidening() {
        val fixture = SubOverloadFixture()
        assertEquals("string", OppoReflect.call(fixture, "pick", "hello"))
        assertEquals("charseq", OppoReflect.call(fixture, "pick", StringBuilder("sb")))
        assertEquals("sub-object", OppoReflect.call(fixture, "pick", 42))
        assertEquals("string", OppoReflect.call(fixture, "pick", null))

        assertEquals("int:7", OppoReflect.call(fixture, "pickNum", 7))
        assertEquals("long:9", OppoReflect.call(fixture, "pickNum", 9L))
        assertEquals("number:1.5", OppoReflect.call(fixture, "pickNum", 1.5))
        assertEquals("long:12", OppoReflect.call(fixture, "widen", 12))

        assertEquals("static-string", OppoReflect.callStatic(SubOverloadFixture::class.java, "staticPick", "abc"))
        assertEquals("static-string", OppoReflect.callStatic(SubOverloadFixture::class.java, "staticPick", null))
        assertEquals("static-object", OppoReflect.callStatic(SubOverloadFixture::class.java, "staticPick", 99))
    }
}
