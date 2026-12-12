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
}
