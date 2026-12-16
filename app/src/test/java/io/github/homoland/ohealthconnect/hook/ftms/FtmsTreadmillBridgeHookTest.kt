package io.github.homoland.ohealthconnect.hook.ftms

import io.github.homoland.ohealthconnect.hook.oppo.OppoReflect
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class FtmsTreadmillBridgeHookTest {
    open class BaseExtData(bytes: ByteArray) {
        @JvmField
        val a: ByteArray = bytes

        fun b(format: Int, offset: Int): Int? {
            if (format != 18) return null
            if (offset + 2 > a.size) return null
            return (a[offset].toInt() and 0xFF) + ((a[offset + 1].toInt() and 0xFF) shl 8)
        }
    }

    /** Mirrors R8-stripped `wr.d extends ej.e` where neither `([B)` nor `()` constructor exists. */
    class StrippedExtData private constructor(@Suppress("UNUSED_PARAMETER") unused: Int) : BaseExtData(ByteArray(0))

    class DirectExtData(bytes: ByteArray) : BaseExtData(bytes)

    @Test
    fun createTreadmillExtData_fallsBackToAllocateInstanceAndFieldAWhenOneArgCtorIsStripped() {
        val payload = byteArrayOf(0x00, 0x00, 0x34, 0x12)

        val extData = FtmsTreadmillBridgeHook.createTreadmillExtData(StrippedExtData::class.java, payload)

        assertSame(StrippedExtData::class.java, extData.javaClass)
        assertArrayEquals(payload, OppoReflect.readField(extData, "a") as ByteArray)
        assertEquals(0x1234, OppoReflect.call(extData, "b", 18, 2))
    }

    @Test
    fun createTreadmillExtData_usesDirectOneArgConstructorWhenPresent() {
        val payload = byteArrayOf(0x00, 0x00, 0x78, 0x56)

        val extData = FtmsTreadmillBridgeHook.createTreadmillExtData(DirectExtData::class.java, payload)

        assertSame(DirectExtData::class.java, extData.javaClass)
        assertArrayEquals(payload, (extData as DirectExtData).a)
        assertEquals(0x5678, OppoReflect.call(extData, "b", 18, 2))
    }
}
