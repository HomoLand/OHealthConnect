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
    fun parseLifeFitnessControlServiceWithoutFtmsUuid_detectsCsafeType() {
        val treadmill = FtmsAdvertParser.parse(
            mac = "02:aa:bb:cc:01:28",
            name = "LF002AABBCC0128128",
            serviceUuids = listOf(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE),
            ftmsServiceData = null,
            rssi = -55,
        )!!
        assertEquals(FtmsMachineType.TREADMILL, treadmill.machineType)
        assertEquals(FtmsVendor.LIFE_FITNESS, treadmill.vendor)
        assertEquals("Life Fitness 跑步机 (01:28)", treadmill.displayName)

        val elliptical = FtmsAdvertParser.parse(
            mac = "02:aa:bb:cc:02:02",
            name = "LF002AABBCC0202202",
            serviceUuids = listOf(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE),
            ftmsServiceData = null,
            rssi = -58,
        )!!
        assertEquals(FtmsMachineType.CROSS_TRAINER, elliptical.machineType)

        val bike = FtmsAdvertParser.parse(
            mac = "02:aa:bb:cc:02:03",
            name = "LF002AABBCC0203203",
            serviceUuids = listOf(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE),
            ftmsServiceData = null,
            rssi = -59,
        )!!
        assertEquals(FtmsMachineType.INDOOR_BIKE, bike.machineType)

        val se3Treadmill = FtmsAdvertParser.parse(
            mac = "02:aa:bb:cc:00:94",
            name = "LF002AABBCC0094094",
            serviceUuids = listOf(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE),
            ftmsServiceData = null,
            rssi = -54,
        )!!
        assertEquals(FtmsMachineType.TREADMILL, se3Treadmill.machineType)

        val se3Cross = FtmsAdvertParser.parse(
            mac = "02:aa:bb:cc:00:89",
            name = "LF002AABBCC0089089",
            serviceUuids = listOf(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE),
            ftmsServiceData = null,
            rssi = -56,
        )!!
        assertEquals(FtmsMachineType.CROSS_TRAINER, se3Cross.machineType)

        val se3Bike = FtmsAdvertParser.parse(
            mac = "02:aa:bb:cc:00:90",
            name = "LF002AABBCC0090090",
            serviceUuids = listOf(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE),
            ftmsServiceData = null,
            rssi = -57,
        )!!
        assertEquals(FtmsMachineType.INDOOR_BIKE, se3Bike.machineType)

        val se3Climber = FtmsAdvertParser.parse(
            mac = "02:aa:bb:cc:00:95",
            name = "LF002AABBCC0095095",
            serviceUuids = listOf(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE),
            ftmsServiceData = null,
            rssi = -58,
        )!!
        assertEquals(FtmsMachineType.STAIR_CLIMBER, se3Climber.machineType)
    }

    @Test
    fun parseCscOrCyclingPowerWithoutFtms_defaultsToIndoorBike() {
        val csc = FtmsAdvertParser.parse(
            mac = "02:11:22:33:44:55",
            name = "StageBike",
            serviceUuids = listOf(FtmsUuids.CSC_SERVICE),
            ftmsServiceData = null,
            rssi = -62,
        )!!
        assertEquals(FtmsMachineType.INDOOR_BIKE, csc.machineType)
        assertEquals(FtmsVendor.GENERIC, csc.vendor)
    }

    @Test
    fun parseStepClimberAndStairClimberBitmask_distinguishesBit2FromBit3() {
        // 2-byte FTMS service data: flags=0x01, bit2=0x04 -> STEP_CLIMBER
        val stepClimber = FtmsAdvertParser.parse(
            mac = "22:33:44:55:66:77",
            name = null,
            serviceUuids = listOf(FtmsUuids.FTMS_SERVICE),
            ftmsServiceData = byteArrayOf(0x01, 0x04),
            rssi = -61,
        )!!
        assertEquals(FtmsMachineType.STEP_CLIMBER, stepClimber.machineType)
        assertEquals("FTMS 踏步机 (66:77)", stepClimber.displayName)

        // 3-byte FTMS service data: flags=0x01, bit3=0x08 -> STAIR_CLIMBER
        val stairClimber = FtmsAdvertParser.parse(
            mac = "22:33:44:55:66:88",
            name = null,
            serviceUuids = listOf(FtmsUuids.FTMS_SERVICE),
            ftmsServiceData = byteArrayOf(0x01, 0x08, 0x00),
            rssi = -62,
        )!!
        assertEquals(FtmsMachineType.STAIR_CLIMBER, stairClimber.machineType)
        assertEquals("FTMS 爬楼机 (66:88)", stairClimber.displayName)

        val namedStepper = FtmsAdvertParser.parse(
            mac = "22:33:44:55:66:99",
            name = "Stepper-01",
            serviceUuids = listOf(FtmsUuids.FTMS_SERVICE),
            ftmsServiceData = null,
            rssi = -65,
        )!!
        assertEquals(FtmsMachineType.STEP_CLIMBER, namedStepper.machineType)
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

    @Test
    fun unknownNameWithZeroBitmap_returnsUnknown_whileTreadmillNameReturnsTreadmill() {
        val unknown = FtmsAdvertParser.parse(
            mac = "22:33:44:55:66:01",
            name = "GenericCardio-99",
            serviceUuids = listOf(FtmsUuids.FTMS_SERVICE),
            ftmsServiceData = byteArrayOf(0x01, 0x00, 0x00),
            rssi = -60,
        )!!
        assertEquals(FtmsMachineType.UNKNOWN, unknown.machineType)

        val treadmill = FtmsAdvertParser.parse(
            mac = "22:33:44:55:66:02",
            name = "Treadmill-01",
            serviceUuids = listOf(FtmsUuids.FTMS_SERVICE),
            ftmsServiceData = byteArrayOf(0x01, 0x00, 0x00),
            rssi = -60,
        )!!
        assertEquals(FtmsMachineType.TREADMILL, treadmill.machineType)
    }

    @Test
    fun parseSyncedLifeFitnessCsafeIdsAndNon18CharNames() {
        // Newly synced CSAFE IDs from LFBleDeviceHelper.e + short (>=5 char) LF... names ending in 3 digits
        val shortTreadmill = FtmsAdvertParser.parse(
            mac = "02:aa:bb:cc:00:41",
            name = "LF041",
            serviceUuids = listOf(FtmsUuids.FTMS_SERVICE),
            ftmsServiceData = null,
            rssi = -55,
        )!!
        assertEquals(FtmsMachineType.TREADMILL, shortTreadmill.machineType)
        assertEquals(FtmsVendor.LIFE_FITNESS, shortTreadmill.vendor)

        val powerMill10 = FtmsAdvertParser.parse(
            mac = "02:aa:bb:cc:00:10",
            name = "LF1234010",
            serviceUuids = listOf(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE),
            ftmsServiceData = null,
            rssi = -56,
        )!!
        assertEquals(FtmsMachineType.STAIR_CLIMBER, powerMill10.machineType)

        val cross136 = FtmsAdvertParser.parse(
            mac = "02:aa:bb:cc:01:36",
            name = "LF002AABBCC0136136",
            serviceUuids = listOf(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE),
            ftmsServiceData = null,
            rssi = -57,
        )!!
        assertEquals(FtmsMachineType.CROSS_TRAINER, cross136.machineType)

        val bike268 = FtmsAdvertParser.parse(
            mac = "02:aa:bb:cc:02:68",
            name = "LF002AABBCC0268268",
            serviceUuids = listOf(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE),
            ftmsServiceData = null,
            rssi = -58,
        )!!
        assertEquals(FtmsMachineType.INDOOR_BIKE, bike268.machineType)

        val treadmill266 = FtmsAdvertParser.parse(
            mac = "02:aa:bb:cc:02:66",
            name = "LF002AABBCC0266266",
            serviceUuids = listOf(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE),
            ftmsServiceData = null,
            rssi = -58,
        )!!
        assertEquals(FtmsMachineType.TREADMILL, treadmill266.machineType)
    }
}
