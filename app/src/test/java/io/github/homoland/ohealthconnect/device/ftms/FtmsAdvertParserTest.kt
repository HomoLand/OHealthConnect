package io.github.homoland.ohealthconnect.device.ftms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FtmsAdvertParserTest {
    @Test
    fun parseLifeFitnessTreadmill_formatsDisplayName() {
        val info = FtmsAdvertParser.parse(
            mac = "02:aa:bb:cc:00:08",
            name = "LF002AABBCC0008094",
            serviceUuids = listOf(FtmsUuids.FTMS_SERVICE),
            ftmsServiceData = byteArrayOf(0x01, 0x01, 0x00),
            rssi = -52,
        )!!
        assertEquals("02:AA:BB:CC:00:08", info.mac)
        assertEquals(FtmsMachineType.TREADMILL, info.machineType)
        assertEquals(FtmsVendor.LIFE_FITNESS, info.vendor)
        assertTrue(info.available)
        assertEquals("Life Fitness 跑步机 (00:08)", info.displayName)
    }

    @Test
    fun parseCrossTrainerAndRowerServiceBitmap() {
        val elliptical = FtmsAdvertParser.parse(
            mac = "11:22:33:44:55:66",
            name = null,
            serviceUuids = listOf(FtmsUuids.FTMS_SERVICE),
            ftmsServiceData = byteArrayOf(0x01, 0x02, 0x00),
            rssi = -64,
        )!!
        assertEquals(FtmsMachineType.CROSS_TRAINER, elliptical.machineType)
        assertEquals("FTMS 椭圆机 (55:66)", elliptical.displayName)

        val bike = FtmsAdvertParser.parse(
            mac = "AA:BB:CC:DD:EE:FF",
            name = "Spin Pro",
            serviceUuids = listOf(FtmsUuids.FTMS_SERVICE),
            ftmsServiceData = byteArrayOf(0x01, 0x20, 0x00),
            rssi = -60,
        )!!
        assertEquals(FtmsMachineType.INDOOR_BIKE, bike.machineType)
        assertEquals(FtmsVendor.GENERIC, bike.vendor)
        assertEquals("Spin Pro (EE:FF)", bike.displayName)
    }

    @Test
    fun nonFtmsBroadcast_returnsNull() {
        assertNull(
            FtmsAdvertParser.parse(
                mac = "11:22:33:44:55:66",
                name = "Precor-123",
                serviceUuids = listOf(FtmsUuids.HRS_SERVICE),
                ftmsServiceData = null,
                rssi = -70,
            ),
        )
    }
}
