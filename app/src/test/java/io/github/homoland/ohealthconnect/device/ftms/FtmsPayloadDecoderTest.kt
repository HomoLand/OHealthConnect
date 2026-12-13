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

    @Test
    fun decodeTreadmillData_handlesStandard1BytePaceAndLifeFitness2BytePace() {
        // flags = 0x05E0: bit 0 clear (speed), bit 5 instPace (0.1 km/min), bit 6 avgPace, bit 7 energy, bit 8 HR, bit 10 elapsed
        val sigBytes = byteArrayOf(
            0xE0.toByte(), 0x05,
            0xB0.toByte(), 0x04, // speed = 1200 (12.00 km/h)
            2, // instPace = 0.2 km/min => 600 / 2 = 300 s/km
            2, // avgPace
            0x32, 0x00, 0x00, 0x00, 0x00, // energy = 50 kcal
            0x8C.toByte(), // HR = 140 bpm
            0xF0.toByte(), 0x00, // elapsed = 240 s
        )
        val sig = FtmsPayloadDecoder.decodeTreadmillData(sigBytes)!!
        assertEquals(1200, sig.speedKmhX100)
        assertEquals(300, sig.instantPaceSecPerKm)
        assertEquals(50, sig.totalEnergyKcal)
        assertEquals(140, sig.heartRateBpm)
        assertEquals(240, sig.elapsedTimeSec)

        // Same flags with Life Fitness uint16 sec/500m paces
        val lfBytes = byteArrayOf(
            0xE0.toByte(), 0x05,
            0x20, 0x03, // speed = 800 (8.00 km/h)
            0xE1.toByte(), 0x00, // instPace = 225 s/500m => 450 s/km
            0xE6.toByte(), 0x00, // avgPace = 230 s/500m
            0x32, 0x00, 0x00, 0x00, 0x00, // energy = 50 kcal
            0x8C.toByte(), // HR = 140 bpm
            0xF0.toByte(), 0x00, // elapsed = 240 s
        )
        val lf = FtmsPayloadDecoder.decodeTreadmillData(lfBytes)!!
        assertEquals(800, lf.speedKmhX100)
        assertEquals(450, lf.instantPaceSecPerKm)
        assertEquals(50, lf.totalEnergyKcal)
        assertEquals(140, lf.heartRateBpm)
        assertEquals(240, lf.elapsedTimeSec)
    }

    @Test
    fun decodeIndoorBikeAndStairClimber_handlesLifeFitnessQuirksAndSteps() {
        // Life Fitness FTMBikeData: bit 0 clear (speed), bit 2 clear (cadence!), bit 4 dist, bit 6 power, bit 9 HR, bit 11 elapsed
        val lfBikeBytes = byteArrayOf(
            0x50, 0x0A,
            0xC4.toByte(), 0x09, // speed = 2500 (25.00 km/h)
            0xB4.toByte(), 0x00, // cadence = 180 * 0.5 = 90 rpm
            0xDC.toByte(), 0x05, 0x00, // dist = 1500 m
            0xDC.toByte(), 0x00, // power = 220 W
            0x98.toByte(), // HR = 152 bpm
            0x58, 0x02, // elapsed = 600 s
        )
        val lfBike = FtmsPayloadDecoder.decodeIndoorBikeData(lfBikeBytes)!!
        assertEquals(2500, lfBike.speedKmhX100)
        assertEquals(90, lfBike.cadenceRpmOrSpm)
        assertEquals(1500, lfBike.totalDistanceMeters)
        assertEquals(220, lfBike.instantPowerWatts)
        assertEquals(152, lfBike.heartRateBpm)
        assertEquals(600, lfBike.elapsedTimeSec)

        // Stair Climber with bit 4 strideCount (192 steps)
        val stairWithSteps = FtmsPayloadDecoder.decodeStairClimberData(
            byteArrayOf(0x1A, 0x01, 0x0C, 0x00, 0x3C, 0x00, 0x24, 0x00, 0xC0.toByte(), 0x00, 0xB4.toByte(), 0x00),
        )!!
        assertEquals(12, stairWithSteps.floorCount)
        assertEquals(60, stairWithSteps.cadenceRpmOrSpm)
        assertEquals(36, stairWithSteps.positiveElevationGainMeters)
        assertEquals(192, stairWithSteps.stepCount)
        assertEquals(180, stairWithSteps.elapsedTimeSec)
    }

    @Test
    fun decodeStepClimberData_bit0ClearAndSet_parsesFloorsStepsCadenceElevationEnergyHrElapsed() {
        // 0x2ACF Step Climber: flags = 0x00BA = bit 1 (spm) | bit 3 (elev) | bit 4 (energy) | bit 5 (hr) | bit 7 (elapsed), bit 0 clear (4B floors+steps)
        val full = FtmsPayloadDecoder.decode(
            FtmsMachineType.STEP_CLIMBER,
            byteArrayOf(
                0xBA.toByte(), 0x00,
                0x08, 0x00, // floors = 8
                0x80.toByte(), 0x00, // steps = 128
                0x46, 0x00, // stepPerMin = 70
                0x19, 0x00, // posElev = 25 m
                0x64, 0x00, 0x20, 0x01, 0x06, // total energy = 100 kcal + perHour + perMin
                0x8A.toByte(), // HR = 138 bpm
                0x58, 0x02, // elapsed = 600 s
            ),
        )!!
        assertEquals(FtmsMachineType.STEP_CLIMBER, full.machineType)
        assertFalse(full.moreData)
        assertEquals(8, full.floorCount)
        assertEquals(128, full.stepCount)
        assertEquals(70, full.cadenceRpmOrSpm)
        assertEquals(25, full.positiveElevationGainMeters)
        assertEquals(100, full.totalEnergyKcal)
        assertEquals(138, full.heartRateBpm)
        assertEquals(600, full.elapsedTimeSec)

        // bit 0 set (no floors/steps): flags = 0x0083 = bit 0 | bit 1 (spm) | bit 7 (elapsed)
        val split = FtmsPayloadDecoder.decodeStepClimberData(
            byteArrayOf(
                0x83.toByte(), 0x00,
                0x40, 0x00, // stepPerMin = 64
                0x2C, 0x01, // elapsed = 300 s
            ),
        )!!
        assertTrue(split.moreData)
        assertNull(split.floorCount)
        assertNull(split.stepCount)
        assertEquals(64, split.cadenceRpmOrSpm)
        assertEquals(300, split.elapsedTimeSec)
    }

    @Test
    fun decodeCrossTrainerAndRower_extractsStrideAndStrokeCountsAndFiltersSentinels() {
        // Cross Trainer: flags (24-bit) = 0x00019B => bit 0 (no speed) | bit 1 (avgSpeed) | bit 3 (stepRate) | bit 4 (strideCount) | bit 7 (resistance) | bit 8 (power)
        val cross = FtmsPayloadDecoder.decodeCrossTrainerData(
            byteArrayOf(
                0x9B.toByte(), 0x01, 0x00,
                0xFF.toByte(), 0xFF.toByte(), // avgSpeed = N/A sentinel
                0x78, 0x00, 0x70, 0x00, // spm = 120, avgSpm = 112
                0xA4.toByte(), 0x06, // strideCount = 1700 * 0.1 = 170
                0xFF.toByte(), 0x7F, // resistance = 0x7FFF sentinel
                0xFF.toByte(), 0x7F, // power = 0x7FFF sentinel
            ),
        )!!
        assertNull(cross.avgSpeedKmhX100)
        assertEquals(120, cross.cadenceRpmOrSpm)
        assertEquals(170, cross.stepCount)
        assertNull(cross.resistanceLevel)
        assertNull(cross.instantPowerWatts)

        // Rower: idle frame with 0xFFFF pace must not synthesize speed/pace, and must expose strokeCount
        val rowerIdle = FtmsPayloadDecoder.decodeRowerData(
            byteArrayOf(
                0x28, 0x00, // bit 3 pace | bit 5 power, bit 0 clear (rate+count)
                0x24, 0x64, 0x00, // strokeRate = 36*0.5 = 18 spm, strokeCount = 100
                0xFF.toByte(), 0xFF.toByte(), // pace = 0xFFFF N/A
                0xFF.toByte(), 0x7F, // power = 0x7FFF N/A
            ),
        )!!
        assertEquals(18, rowerIdle.strokeRateSpm)
        assertEquals(100, rowerIdle.stepCount)
        assertNull(rowerIdle.speedKmhX100)
        assertNull(rowerIdle.instantPaceSecPerKm)
        assertNull(rowerIdle.instantPowerWatts)

        // Treadmill & Bike & Cycling Power 0x7FFF/0xFFFF sentinels
        val tmSentinel = FtmsPayloadDecoder.decodeTreadmillData(
            byteArrayOf(
                0x00, 0x10, // bit 12 force/power
                0xFF.toByte(), 0xFF.toByte(), // speed = 0xFFFF N/A
                0x00, 0x00, // belt force
                0xFF.toByte(), 0x7F, // power = 0x7FFF N/A
            ),
        )!!
        assertNull(tmSentinel.speedKmhX100)
        assertNull(tmSentinel.instantPowerWatts)

        val bikeSentinel = FtmsPayloadDecoder.decodeIndoorBikeData(
            byteArrayOf(
                0x66, 0x00, // bit 0 clear (speed), bit 1 avgSpeed, bit 2 cadence, bit 5 resistance, bit 6 power
                0xFF.toByte(), 0xFF.toByte(), // speed = N/A
                0x20, 0x03, // avgSpeed = 800
                0xFF.toByte(), 0xFF.toByte(), // cadence = N/A
                0xFF.toByte(), 0x7F, // resistance = N/A
                0xFF.toByte(), 0x7F, // power = N/A
            ),
        )!!
        assertNull(bikeSentinel.speedKmhX100)
        assertEquals(800, bikeSentinel.avgSpeedKmhX100)
        assertNull(bikeSentinel.cadenceRpmOrSpm)
        assertNull(bikeSentinel.resistanceLevel)
        assertNull(bikeSentinel.instantPowerWatts)

        val cpNa = FtmsPayloadDecoder.decodeCyclingPowerMeasurement(
            byteArrayOf(0x00, 0x00, 0xFF.toByte(), 0x7F),
        )!!
        assertNull(cpNa.instantPowerWatts)
    }

    @Test
    fun decodeFitnessMachineFeature_trainingStatus_andMachineStatus() {
        // 0x2ACC: machineFeatures = 0x0000568F (cadence, dist, incline, resist, energy, hr, elapsed, power), target = 0x00000003
        val features = FtmsPayloadDecoder.decodeFitnessMachineFeature(
            byteArrayOf(0x8F.toByte(), 0x56, 0x00, 0x00, 0x03, 0x00, 0x00, 0x00),
        )!!
        assertEquals(0x0000568FL, features.machineFeatures)
        assertEquals(0x00000003L, features.targetSettingFeatures)
        assertTrue(features.supportsCadence)
        assertTrue(features.supportsTotalDistance)
        assertTrue(features.supportsInclination)
        assertTrue(features.supportsResistanceLevel)
        assertTrue(features.supportsExpendedEnergy)
        assertTrue(features.supportsHeartRate)
        assertTrue(features.supportsElapsedTime)
        assertTrue(features.supportsPower)
        assertFalse(features.supportsElevationGain)
        assertNull(FtmsPayloadDecoder.decodeFitnessMachineFeature(byteArrayOf(0x01, 0x02)))

        // 0x2AD3 Training Status
        val manual = FtmsPayloadDecoder.decodeTrainingStatus(byteArrayOf(0x00, 0x0D))!!
        assertEquals("MANUAL_MODE", manual.statusName)
        assertTrue(manual.isActiveWorkout)
        assertFalse(manual.isIdleOrPost)
        assertNull(manual.statusString)

        val postWithText = FtmsPayloadDecoder.decodeTrainingStatus(
            byteArrayOf(0x01, 0x0F, 'D'.code.toByte(), 'o'.code.toByte(), 'n'.code.toByte(), 'e'.code.toByte(), 0x00),
        )!!
        assertEquals("POST_WORKOUT", postWithText.statusName)
        assertFalse(postWithText.isActiveWorkout)
        assertTrue(postWithText.isIdleOrPost)
        assertEquals("Done", postWithText.statusString)

        // 0x2ADA Machine Status
        assertEquals(FtmsMachineStatusKind.RESET, FtmsPayloadDecoder.decodeMachineStatus(byteArrayOf(0x01))!!.kind)
        assertEquals(FtmsMachineStatusKind.STOPPED_BY_USER, FtmsPayloadDecoder.decodeMachineStatus(byteArrayOf(0x02, 0x01))!!.kind)
        val stdPause = FtmsPayloadDecoder.decodeMachineStatus(byteArrayOf(0x02, 0x02))!!
        assertEquals(FtmsMachineStatusKind.PAUSED_BY_USER, stdPause.kind)
        assertFalse(stdPause.isShortPauseQuirk)
        val lfPause = FtmsPayloadDecoder.decodeMachineStatus(byteArrayOf(0x02))!!
        assertEquals(FtmsMachineStatusKind.PAUSED_BY_USER, lfPause.kind)
        assertTrue(lfPause.isShortPauseQuirk)
        assertEquals(FtmsMachineStatusKind.STOPPED_BY_SAFETY_KEY, FtmsPayloadDecoder.decodeMachineStatus(byteArrayOf(0x03))!!.kind)
        assertEquals(FtmsMachineStatusKind.STARTED_OR_RESUMED, FtmsPayloadDecoder.decodeMachineStatus(byteArrayOf(0x04))!!.kind)
        assertEquals(FtmsMachineStatusKind.TARGET_CHANGED, FtmsPayloadDecoder.decodeMachineStatus(byteArrayOf(0x05, 0x64, 0x00))!!.kind)
        assertEquals(FtmsMachineStatusKind.CONTROL_PERMISSION_LOST, FtmsPayloadDecoder.decodeMachineStatus(byteArrayOf(0xFF.toByte()))!!.kind)
    }

    @Test
    fun truncatedPacketsDoNotMisreadResidualBytesAsTrailingFields_andMachineTypeLookupMatchesUuid() {
        // CrossTrainer (!moreData requires 2B speed, flags also sets bit 13 elapsed = 0x2000), only 1 byte payload after flags
        val truncCross = FtmsPayloadDecoder.decodeCrossTrainerData(byteArrayOf(0x00, 0x20, 0x00, 0x99.toByte()))!!
        assertNull(truncCross.speedKmhX100)
        assertNull(truncCross.elapsedTimeSec)

        // StepClimber (!moreData requires 2B floors + 2B steps, bit 7 elapsed = 0x0080): 3 bytes after flags truncates steps and must not leak byte 3 into elapsed
        val truncStep = FtmsPayloadDecoder.decodeStepClimberData(byteArrayOf(0x80.toByte(), 0x00, 0x05, 0x00, 0x99.toByte()))!!
        assertEquals(5, truncStep.floorCount)
        assertNull(truncStep.stepCount)
        assertNull(truncStep.elapsedTimeSec)

        // StairClimber (!moreData requires 2B floors, bit 8 elapsed = 0x0100), only 1 byte after flags
        val truncStair = FtmsPayloadDecoder.decodeStairClimberData(byteArrayOf(0x00, 0x01, 0x05))!!
        assertNull(truncStair.floorCount)
        assertNull(truncStair.elapsedTimeSec)

        // Rower (!moreData requires 1B rate + 2B count, bit 11 elapsed = 0x0800): 2 bytes after flags yields rate and truncates count/elapsed
        val truncRower = FtmsPayloadDecoder.decodeRowerData(byteArrayOf(0x00, 0x08, 0x28, 0x10))!!
        assertEquals(20, truncRower.strokeRateSpm)
        assertNull(truncRower.stepCount)
        assertNull(truncRower.elapsedTimeSec)

        // IndoorBike (!moreData requires 2B speed, bit 11 elapsed = 0x0800), only 1 byte after flags
        val truncBike = FtmsPayloadDecoder.decodeIndoorBikeData(byteArrayOf(0x00, 0x08, 0x55))!!
        assertNull(truncBike.speedKmhX100)
        assertNull(truncBike.elapsedTimeSec)

        // Data-driven FtmsMachineType lookups
        for (t in FtmsMachineType.dataTypes) {
            assertEquals(t, FtmsMachineType.fromAdvertBitmap(t.advertBitMask))
            assertEquals(t, FtmsMachineType.fromDataCharUuid(t.dataCharUuid!!))
        }
        assertNull(FtmsMachineType.fromAdvertBitmap(0))
        assertNull(FtmsMachineType.fromDataCharUuid(FtmsUuids.HRS_SERVICE))
    }

    @Test
    fun decodeIndoorBike_handlesTruncatedStandardLfInvertedGateAndCscCoasting() {
        // 2-byte truncated standard 0x2AD2 (flags=0x0001: moreData=true, no cadence -> length=2 matches standard, not LF +2B)
        val stdMinimal = FtmsPayloadDecoder.decodeIndoorBikeData(byteArrayOf(0x01, 0x00))!!
        assertTrue(stdMinimal.moreData)
        assertNull(stdMinimal.speedKmhX100)
        assertNull(stdMinimal.cadenceRpmOrSpm)

        // Truncated 2-byte packet claiming speed (flags=0x0000 -> speed missing) -> null speed & null LF cadence
        val truncatedBike = FtmsPayloadDecoder.decodeIndoorBikeData(byteArrayOf(0x00, 0x00))!!
        assertNull(truncatedBike.speedKmhX100)
        assertNull(truncatedBike.cadenceRpmOrSpm)

        // LF 0x2AD2 with bit 2 == 0 and exact +2B cadence payload (flags=0x0000 -> speed 2B + LF cadence 2B = 6B)
        val lfBike = FtmsPayloadDecoder.decodeIndoorBikeData(
            byteArrayOf(0x00, 0x00, 0xB0.toByte(), 0x04, 0x96.toByte(), 0x00),
        )!!
        assertEquals(1200, lfBike.speedKmhX100)
        assertEquals(75, lfBike.cadenceRpmOrSpm)

        // Standard 0x2AD2 with bit 2 == 1 gates off LF inversion even when size is 6B
        val stdCadence = FtmsPayloadDecoder.decodeIndoorBikeData(
            byteArrayOf(0x04, 0x00, 0xB0.toByte(), 0x04, 0x96.toByte(), 0x00),
        )!!
        assertEquals(1200, stdCadence.speedKmhX100)
        assertEquals(75, stdCadence.cadenceRpmOrSpm)

        // LF 0x2AD2 with bit 2 == 1 when cadence IS omitted (length matches inverted LF length, not standard)
        // flags = 0x0A54: bit 0 clear (speed 2B), bit 2 set (LF omits cadence!), bit 4 dist (3B), bit 6 power (2B), bit 9 HR (1B), bit 11 elapsed (2B) => total 12B
        val lfBit2Omitted = FtmsPayloadDecoder.decodeIndoorBikeData(
            byteArrayOf(
                0x54, 0x0A,
                0xC4.toByte(), 0x09, // speed = 2500
                0xDC.toByte(), 0x05, 0x00, // dist = 1500 m (NOT shifted by +2B cadence!)
                0xDC.toByte(), 0x00, // power = 220 W
                0x98.toByte(), // HR = 152 bpm
                0x58, 0x02, // elapsed = 600 s
            ),
        )!!
        assertEquals(2500, lfBit2Omitted.speedKmhX100)
        assertNull(lfBit2Omitted.cadenceRpmOrSpm)
        assertEquals(1500, lfBit2Omitted.totalDistanceMeters)
        assertEquals(220, lfBit2Omitted.instantPowerWatts)
        assertEquals(152, lfBit2Omitted.heartRateBpm)
        assertEquals(600, lfBit2Omitted.elapsedTimeSec)

        // CSC coasting: identical wheel/crank revolutions and timestamps yield 0 speed and 0 cadence
        val cscBytes = byteArrayOf(
            0x03,
            0x64, 0x00, 0x00, 0x00, // wheelRevs = 100
            0x00, 0x08,             // wheelTime = 2048
            0x14, 0x00,             // crankRevs = 20
            0x00, 0x08,             // crankTime = 2048
        )
        val first = FtmsPayloadDecoder.decodeCscMeasurement(cscBytes)!!
        val coasting = FtmsPayloadDecoder.decodeCscMeasurement(cscBytes, prevState = first.state)!!
        assertEquals(0, coasting.sample.speedKmhX100)
        assertEquals(0, coasting.sample.cadenceRpmOrSpm)
    }
}
