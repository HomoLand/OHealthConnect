package io.github.homoland.ohealthconnect.device.ftms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FtmsPayloadDecoderTest {
    @Test
    fun decodeTreadmillData_bit0Clear_includesSpeedDistanceInclineElevationEnergyHrElapsed() {
        // flags = 0x059E = bits 1,2,3,4,7,8,10 set; bit 0 CLEAR => speed present
        // Wait: 0x0004 (dist) | 0x0008 (incline) | 0x0010 (elev) | 0x0080 (energy) | 0x0100 (hr) | 0x0400 (elapsed) = 0x059C
        val bytes = byteArrayOf(
            0x9C.toByte(), 0x05,
            0x60, 0x03, // speed = 864 => 8.64 km/h
            0xE8.toByte(), 0x03, 0x00, // distance = 1000 m (uint24)
            0x32, 0x00, // incline = +50 => 5.0%
            0x19, 0x00, // ramp angle = +25 => 2.5 deg
            0x68, 0x01, // pos elevation = 360 * 0.1m = 36.0m => 36m
            0x00, 0x00, // neg elevation = 0m
            0x4B, 0x00, 0x10, 0x01, 0x05, // energy total = 75 kcal, perHour, perMin
            0x92.toByte(), // HR = 146 bpm
            0x2C, 0x01, // elapsed = 300 s
        )
        val sample = FtmsPayloadDecoder.decodeTreadmillData(bytes)!!
        assertFalse(sample.moreData)
        assertEquals(864, sample.speedKmhX100)
        assertEquals(1000, sample.totalDistanceMeters)
        assertEquals(50, sample.inclinePctX10)
        assertEquals(25, sample.rampAngleDegX10)
        assertEquals(36, sample.positiveElevationGainMeters)
        assertEquals(75, sample.totalEnergyKcal)
        assertEquals(146, sample.heartRateBpm)
        assertEquals(300, sample.elapsedTimeSec)
    }

    @Test
    fun decodeTreadmillData_bit0Set_omitsSpeedWithoutShiftingFields() {
        // flags = 0x0405 = bit 0 (More Data, NO speed) | bit 2 (Distance) | bit 10 (Elapsed)
        val bytes = byteArrayOf(
            0x05, 0x04,
            0xD2.toByte(), 0x04, 0x00, // distance = 1234 m directly at offset 2!
            0x58, 0x02, // elapsed = 600 s
        )
        val sample = FtmsPayloadDecoder.decodeTreadmillData(bytes)!!
        assertTrue(sample.moreData)
        assertNull(sample.speedKmhX100)
        assertEquals(1234, sample.totalDistanceMeters)
        assertEquals(600, sample.elapsedTimeSec)
    }

    @Test
    fun decodeTreadmillData_negativeSlopeAndEnergySentinel_handledCorrectly() {
        // flags = 0x0089 = bit 0 (no speed) | bit 3 (incline) | bit 7 (energy)
        val bytes = byteArrayOf(
            0x89.toByte(), 0x00,
            0xEC.toByte(), 0xFF.toByte(), // incline = -20 => -2.0%
            0xF6.toByte(), 0xFF.toByte(), // ramp = -10
            0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00, 0x00, // energy = 0xFFFF sentinel
        )
        val sample = FtmsPayloadDecoder.decodeTreadmillData(bytes)!!
        assertEquals(-20, sample.inclinePctX10)
        assertEquals(-10, sample.rampAngleDegX10)
        assertNull(sample.totalEnergyKcal)
    }

    @Test
    fun decodeTreadmillData_truncated_returnsNullOrSafeSample() {
        assertNull(FtmsPayloadDecoder.decodeTreadmillData(byteArrayOf(0x00)))
        val partial = FtmsPayloadDecoder.decodeTreadmillData(byteArrayOf(0x04, 0x00, 0x10, 0x00))
        assertNotNull(partial)
        assertNull(partial!!.totalDistanceMeters)
    }

    @Test
    fun decodeCrossTrainerData_uses24BitFlags() {
        // flags (24-bit) = 0x002804: bit 2 dist, bit 11 HR, bit 13 elapsed; bit 0 clear => speed at offset 3
        val bytes = byteArrayOf(
            0x04, 0x28, 0x00,
            0xF4.toByte(), 0x01, // speed = 500 (5.00 km/h)
            0x50, 0x00, 0x00, // dist = 80m
            0x84.toByte(), // HR = 132
            0x3C, 0x00, // elapsed = 60s
        )
        val sample = FtmsPayloadDecoder.decodeCrossTrainerData(bytes)!!
        assertEquals(FtmsMachineType.CROSS_TRAINER, sample.machineType)
        assertEquals(500, sample.speedKmhX100)
        assertEquals(80, sample.totalDistanceMeters)
        assertEquals(132, sample.heartRateBpm)
        assertEquals(60, sample.elapsedTimeSec)
    }

    @Test
    fun decodeStairClimber_rower_indoorBike_andHr() {
        // Stair Climber: flags = 0x010A = bit 1 (spm) | bit 3 (elev) | bit 8 (elapsed), bit 0 clear (floors)
        val stair = FtmsPayloadDecoder.decodeStairClimberData(
            byteArrayOf(0x0A, 0x01, 0x0C, 0x00, 0x3C, 0x00, 0x24, 0x00, 0xB4.toByte(), 0x00),
        )!!
        assertEquals(12, stair.floorCount)
        assertEquals(60, stair.cadenceRpmOrSpm)
        assertEquals(36, stair.positiveElevationGainMeters)
        assertEquals(180, stair.elapsedTimeSec)

        // Rower: flags = 0x082C = bit 2 dist | bit 3 pace | bit 5 power | bit 11 elapsed, bit 0 clear (strokeRate + count)
        val rower = FtmsPayloadDecoder.decodeRowerData(
            byteArrayOf(
                0x2C, 0x08,
                56, 0x10, 0x00, // strokeRate = 28 spm, count = 16
                0xE8.toByte(), 0x03, 0x00, // dist = 1000 m
                0x78, 0x00, // pace = 120 s / 500m
                0xC8.toByte(), 0x00, // power = 200 W
                0xF0.toByte(), 0x00, // elapsed = 240 s
            ),
        )!!
        assertEquals(28, rower.strokeRateSpm)
        assertEquals(1000, rower.totalDistanceMeters)
        assertEquals(240, rower.instantPaceSecPerKm)
        assertEquals(200, rower.instantPowerWatts)
        assertEquals(240, rower.elapsedTimeSec)

        // Indoor Bike: flags = 0x0844 = bit 2 cadence | bit 6 power | bit 11 elapsed, bit 0 clear (speed)
        val bike = FtmsPayloadDecoder.decodeIndoorBikeData(
            byteArrayOf(
                0x44, 0x08,
                0xC4.toByte(), 0x09, // speed = 25.00 km/h
                0xB4.toByte(), 0x00, // cadence = 180 * 0.5 = 90 rpm
                0xFA.toByte(), 0x00, // power = 250 W
                0x2C, 0x01, // elapsed = 300 s
            ),
        )!!
        assertEquals(2500, bike.speedKmhX100)
        assertEquals(90, bike.cadenceRpmOrSpm)
        assertEquals(250, bike.instantPowerWatts)
        assertEquals(300, bike.elapsedTimeSec)

        // HRS 8-bit and 16-bit
        assertEquals(142, FtmsPayloadDecoder.decodeHrMeasurement(byteArrayOf(0x06, 0x8E.toByte())))
        assertEquals(175, FtmsPayloadDecoder.decodeHrMeasurement(byteArrayOf(0x01, 0xAF.toByte(), 0x00)))
    }
}
