package io.github.homoland.ohealthconnect.device.ftms.vendor

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class LifeFitnessPluginTest {
    @Test
    fun encodeUserDataCharacteristics_matchesBluetoothSigFormats() {
        assertArrayEquals(byteArrayOf(30), LifeFitnessUserDataCodec.encodeAge(30))
        assertArrayEquals(byteArrayOf(0x00), LifeFitnessUserDataCodec.encodeGender(true))
        assertArrayEquals(byteArrayOf(0x01), LifeFitnessUserDataCodec.encodeGender(false))
        // 72.5 kg * 200 = 14500 = 0x38A4 => [0xA4, 0x38]
        assertArrayEquals(byteArrayOf(0xA4.toByte(), 0x38), LifeFitnessUserDataCodec.encodeWeight(72.5))
        // 178 cm = 0x00B2 => [0xB2, 0x00]
        assertArrayEquals(byteArrayOf(0xB2.toByte(), 0x00), LifeFitnessUserDataCodec.encodeHeight(178.0))
    }
}
