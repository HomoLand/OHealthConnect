package io.github.homoland.ohealthconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeFormatTest {
    @Test
    fun normalizeMac_acceptsColonsHyphensBareHexAndRejectsInvalid() {
        assertEquals("AA:BB:CC:DD:EE:FF", BridgeFormat.normalizeMac("aa:bb:cc:dd:ee:ff"))
        assertEquals("AA:BB:CC:DD:EE:FF", BridgeFormat.normalizeMac(" aa-bb-cc-dd-ee-ff "))
        assertEquals("AA:BB:CC:DD:EE:FF", BridgeFormat.normalizeMac("aabbccddeeff"))
        assertNull(BridgeFormat.normalizeMac(null))
        assertNull(BridgeFormat.normalizeMac(""))
        assertNull(BridgeFormat.normalizeMac("ZZ:BB:CC:DD:EE:FF"))
        assertNull(BridgeFormat.normalizeMac("AA:BB:CC:DD:EE"))
    }

    @Test
    fun normalizeMacKey_macSuffix_andToHex() {
        assertEquals("AA:BB:CC:DD:EE:FF", BridgeFormat.normalizeMacKey("aa-bb-cc-dd-ee-ff"))
        assertEquals("CUSTOM_ID", BridgeFormat.normalizeMacKey(" custom_id "))
        assertEquals("EE:FF", BridgeFormat.macSuffix("aa:bb:cc:dd:ee:ff"))
        assertEquals("00:00", BridgeFormat.macSuffix("invalid"))
        assertEquals("000aff", BridgeFormat.toHex(byteArrayOf(0x00, 0x0A, 0xFF.toByte())))
        assertTrue(72 in BridgeFormat.VALID_HR_RANGE)
        assertFalse(20 in BridgeFormat.VALID_HR_RANGE)
    }
}
