package io.github.homoland.ohealthconnect.device.ftms

data class FtmsSample(
    val machineType: FtmsMachineType,
    val moreData: Boolean,
    val speedKmhX100: Int? = null,
    val avgSpeedKmhX100: Int? = null,
    val totalDistanceMeters: Int? = null,
    val inclinePctX10: Int? = null,
    val rampAngleDegX10: Int? = null,
    val positiveElevationGainMeters: Int? = null,
    val negativeElevationGainMeters: Int? = null,
    val instantPaceSecPerKm: Int? = null,
    val totalEnergyKcal: Int? = null,
    val heartRateBpm: Int? = null,
    val elapsedTimeSec: Int? = null,
    val cadenceRpmOrSpm: Int? = null,
    val strokeRateSpm: Int? = null,
    val instantPowerWatts: Int? = null,
    val resistanceLevel: Int? = null,
    val stepCount: Int? = null,
    val floorCount: Int? = null,
)

/** Strict little-endian Bluetooth SIG FTMS 1.0 and BLE HRS 1.0 frame decoder. */
object FtmsPayloadDecoder {
    private const val ENERGY_NOT_AVAILABLE = 0xFFFF

    fun decode(machineType: FtmsMachineType, bytes: ByteArray): FtmsSample? = when (machineType) {
        FtmsMachineType.TREADMILL -> decodeTreadmillData(bytes)
        FtmsMachineType.CROSS_TRAINER -> decodeCrossTrainerData(bytes)
        FtmsMachineType.STAIR_CLIMBER -> decodeStairClimberData(bytes)
        FtmsMachineType.ROWER -> decodeRowerData(bytes)
        FtmsMachineType.INDOOR_BIKE -> decodeIndoorBikeData(bytes)
        FtmsMachineType.UNKNOWN -> decodeTreadmillData(bytes)
    }

    /**
     * FTMS 0x2ACD Treadmill Data.
     * Note Bit 0 (More Data) is inverted: 0 => Instantaneous Speed IS present; 1 => NOT present.
     */
    fun decodeTreadmillData(bytes: ByteArray): FtmsSample? {
        if (bytes.size < 2) return null
        val flags = u16(bytes, 0)
        var cursor = 2
        val moreData = (flags and 0x0001) != 0

        var speed: Int? = null
        var avgSpeed: Int? = null
        var distance: Int? = null
        var incline: Int? = null
        var rampAngle: Int? = null
        var posElev: Int? = null
        var negElev: Int? = null
        var paceSecKm: Int? = null
        var energy: Int? = null
        var hr: Int? = null
        var elapsed: Int? = null
        var power: Int? = null

        if (!moreData) {
            if (cursor + 2 > bytes.size) return FtmsSample(FtmsMachineType.TREADMILL, moreData)
            speed = u16(bytes, cursor)
            cursor += 2
        }
        if ((flags and 0x0002) != 0) {
            if (cursor + 2 <= bytes.size) avgSpeed = u16(bytes, cursor)
            cursor += 2
        }
        if ((flags and 0x0004) != 0) {
            if (cursor + 3 <= bytes.size) distance = u24(bytes, cursor)
            cursor += 3
        }
        if ((flags and 0x0008) != 0) {
            if (cursor + 4 <= bytes.size) {
                val rawInc = s16(bytes, cursor)
                if (rawInc != 0x7FFF) incline = rawInc
                val rawRamp = s16(bytes, cursor + 2)
                if (rawRamp != 0x7FFF) rampAngle = rawRamp
            }
            cursor += 4
        }
        if ((flags and 0x0010) != 0) {
            if (cursor + 4 <= bytes.size) {
                // Positive & negative elevation gain in 0.1m resolution -> meters
                posElev = (u16(bytes, cursor) + 5) / 10
                negElev = (u16(bytes, cursor + 2) + 5) / 10
            }
            cursor += 4
        }
        if ((flags and 0x0020) != 0) {
            if (cursor + 1 <= bytes.size) {
                // Instantaneous Pace: uint8 in 0.1 min/km = 6 seconds/km per raw unit
                val rawPace = u8(bytes, cursor)
                if (rawPace > 0) paceSecKm = rawPace * 6
            }
            cursor += 1
        }
        if ((flags and 0x0040) != 0) {
            cursor += 1
        }
        if ((flags and 0x0080) != 0) {
            if (cursor + 2 <= bytes.size) {
                val rawTotal = u16(bytes, cursor)
                if (rawTotal != ENERGY_NOT_AVAILABLE) energy = rawTotal
            }
            cursor += 5
        }
        if ((flags and 0x0100) != 0) {
            if (cursor + 1 <= bytes.size) {
                val bpm = u8(bytes, cursor)
                if (bpm > 0) hr = bpm
            }
            cursor += 1
        }
        if ((flags and 0x0200) != 0) {
            cursor += 1
        }
        if ((flags and 0x0400) != 0) {
            if (cursor + 2 <= bytes.size) elapsed = u16(bytes, cursor)
            cursor += 2
        }
        if ((flags and 0x0800) != 0) {
            cursor += 2
        }
        if ((flags and 0x1000) != 0) {
            if (cursor + 4 <= bytes.size) {
                val rawPower = s16(bytes, cursor + 2)
                if (rawPower >= 0) power = rawPower
            }
        }

        return FtmsSample(
            machineType = FtmsMachineType.TREADMILL,
            moreData = moreData,
            speedKmhX100 = speed,
            avgSpeedKmhX100 = avgSpeed,
            totalDistanceMeters = distance,
            inclinePctX10 = incline,
            rampAngleDegX10 = rampAngle,
            positiveElevationGainMeters = posElev,
            negativeElevationGainMeters = negElev,
            instantPaceSecPerKm = paceSecKm,
            totalEnergyKcal = energy,
            heartRateBpm = hr,
            elapsedTimeSec = elapsed,
            instantPowerWatts = power,
        )
    }

    /** FTMS 0x2ACE Cross Trainer Data (24-bit flags!). */
    fun decodeCrossTrainerData(bytes: ByteArray): FtmsSample? {
        if (bytes.size < 3) return null
        val flags = u24(bytes, 0)
        var cursor = 3
        val moreData = (flags and 0x0001) != 0

        var speed: Int? = null
        var avgSpeed: Int? = null
        var distance: Int? = null
        var stepPerMin: Int? = null
        var posElev: Int? = null
        var negElev: Int? = null
        var incline: Int? = null
        var rampAngle: Int? = null
        var resistance: Int? = null
        var power: Int? = null
        var energy: Int? = null
        var hr: Int? = null
        var elapsed: Int? = null

        if (!moreData && cursor + 2 <= bytes.size) {
            speed = u16(bytes, cursor)
            cursor += 2
        }
        if ((flags and 0x0002) != 0) {
            if (cursor + 2 <= bytes.size) avgSpeed = u16(bytes, cursor)
            cursor += 2
        }
        if ((flags and 0x0004) != 0) {
            if (cursor + 3 <= bytes.size) distance = u24(bytes, cursor)
            cursor += 3
        }
        if ((flags and 0x0008) != 0) {
            if (cursor + 4 <= bytes.size) {
                val spm = u16(bytes, cursor)
                if (spm != 0xFFFF) stepPerMin = spm
            }
            cursor += 4
        }
        if ((flags and 0x0010) != 0) cursor += 2
        if ((flags and 0x0020) != 0) {
            if (cursor + 4 <= bytes.size) {
                posElev = u16(bytes, cursor)
                negElev = u16(bytes, cursor + 2)
            }
            cursor += 4
        }
        if ((flags and 0x0040) != 0) {
            if (cursor + 4 <= bytes.size) {
                val rawInc = s16(bytes, cursor)
                if (rawInc != 0x7FFF) incline = rawInc
                val rawRamp = s16(bytes, cursor + 2)
                if (rawRamp != 0x7FFF) rampAngle = rawRamp
            }
            cursor += 4
        }
        if ((flags and 0x0080) != 0) {
            if (cursor + 2 <= bytes.size) resistance = s16(bytes, cursor) / 10
            cursor += 2
        }
        if ((flags and 0x0100) != 0) {
            if (cursor + 2 <= bytes.size) power = s16(bytes, cursor)
            cursor += 2
        }
        if ((flags and 0x0200) != 0) cursor += 2
        if ((flags and 0x0400) != 0) {
            if (cursor + 2 <= bytes.size) {
                val rawTotal = u16(bytes, cursor)
                if (rawTotal != ENERGY_NOT_AVAILABLE) energy = rawTotal
            }
            cursor += 5
        }
        if ((flags and 0x0800) != 0) {
            if (cursor + 1 <= bytes.size) {
                val bpm = u8(bytes, cursor)
                if (bpm > 0) hr = bpm
            }
            cursor += 1
        }
        if ((flags and 0x1000) != 0) cursor += 1
        if ((flags and 0x2000) != 0) {
            if (cursor + 2 <= bytes.size) elapsed = u16(bytes, cursor)
        }

        return FtmsSample(
            machineType = FtmsMachineType.CROSS_TRAINER,
            moreData = moreData,
            speedKmhX100 = speed,
            avgSpeedKmhX100 = avgSpeed,
            totalDistanceMeters = distance,
            inclinePctX10 = incline,
            rampAngleDegX10 = rampAngle,
            positiveElevationGainMeters = posElev,
            negativeElevationGainMeters = negElev,
            totalEnergyKcal = energy,
            heartRateBpm = hr,
            elapsedTimeSec = elapsed,
            cadenceRpmOrSpm = stepPerMin,
            instantPowerWatts = power,
            resistanceLevel = resistance,
        )
    }

    /** FTMS 0x2AD0 Stair Climber Data (16-bit flags). */
    fun decodeStairClimberData(bytes: ByteArray): FtmsSample? {
        if (bytes.size < 2) return null
        val flags = u16(bytes, 0)
        var cursor = 2
        val moreData = (flags and 0x0001) != 0

        var floors: Int? = null
        var stepPerMin: Int? = null
        var posElev: Int? = null
        var energy: Int? = null
        var hr: Int? = null
        var elapsed: Int? = null

        if (!moreData && cursor + 2 <= bytes.size) {
            floors = u16(bytes, cursor)
            cursor += 2
        }
        if ((flags and 0x0002) != 0) {
            if (cursor + 2 <= bytes.size) stepPerMin = u16(bytes, cursor)
            cursor += 2
        }
        if ((flags and 0x0004) != 0) cursor += 2
        if ((flags and 0x0008) != 0) {
            if (cursor + 2 <= bytes.size) posElev = u16(bytes, cursor)
            cursor += 2
        }
        if ((flags and 0x0010) != 0) cursor += 2
        if ((flags and 0x0020) != 0) {
            if (cursor + 2 <= bytes.size) {
                val rawTotal = u16(bytes, cursor)
                if (rawTotal != ENERGY_NOT_AVAILABLE) energy = rawTotal
            }
            cursor += 5
        }
        if ((flags and 0x0040) != 0) {
            if (cursor + 1 <= bytes.size) {
                val bpm = u8(bytes, cursor)
                if (bpm > 0) hr = bpm
            }
            cursor += 1
        }
        if ((flags and 0x0080) != 0) cursor += 1
        if ((flags and 0x0100) != 0) {
            if (cursor + 2 <= bytes.size) elapsed = u16(bytes, cursor)
        }

        return FtmsSample(
            machineType = FtmsMachineType.STAIR_CLIMBER,
            moreData = moreData,
            positiveElevationGainMeters = posElev,
            totalEnergyKcal = energy,
            heartRateBpm = hr,
            elapsedTimeSec = elapsed,
            cadenceRpmOrSpm = stepPerMin,
            floorCount = floors,
        )
    }

    /** FTMS 0x2AD1 Rower Data (16-bit flags). */
    fun decodeRowerData(bytes: ByteArray): FtmsSample? {
        if (bytes.size < 2) return null
        val flags = u16(bytes, 0)
        var cursor = 2
        val moreData = (flags and 0x0001) != 0

        var strokeRate: Int? = null
        var distance: Int? = null
        var pace500mSec: Int? = null
        var power: Int? = null
        var resistance: Int? = null
        var energy: Int? = null
        var hr: Int? = null
        var elapsed: Int? = null

        if (!moreData && cursor + 3 <= bytes.size) {
            // Stroke Rate: 0.5 stroke/min resolution
            strokeRate = u8(bytes, cursor) / 2
            cursor += 3 // + uint16 Stroke Count
        }
        if ((flags and 0x0002) != 0) cursor += 1
        if ((flags and 0x0004) != 0) {
            if (cursor + 3 <= bytes.size) distance = u24(bytes, cursor)
            cursor += 3
        }
        if ((flags and 0x0008) != 0) {
            if (cursor + 2 <= bytes.size) pace500mSec = u16(bytes, cursor)
            cursor += 2
        }
        if ((flags and 0x0010) != 0) cursor += 2
        if ((flags and 0x0020) != 0) {
            if (cursor + 2 <= bytes.size) power = s16(bytes, cursor)
            cursor += 2
        }
        if ((flags and 0x0040) != 0) cursor += 2
        if ((flags and 0x0080) != 0) {
            if (cursor + 2 <= bytes.size) resistance = s16(bytes, cursor)
            cursor += 2
        }
        if ((flags and 0x0100) != 0) {
            if (cursor + 2 <= bytes.size) {
                val rawTotal = u16(bytes, cursor)
                if (rawTotal != ENERGY_NOT_AVAILABLE) energy = rawTotal
            }
            cursor += 5
        }
        if ((flags and 0x0200) != 0) {
            if (cursor + 1 <= bytes.size) {
                val bpm = u8(bytes, cursor)
                if (bpm > 0) hr = bpm
            }
            cursor += 1
        }
        if ((flags and 0x0400) != 0) cursor += 1
        if ((flags and 0x0800) != 0) {
            if (cursor + 2 <= bytes.size) elapsed = u16(bytes, cursor)
        }

        // Convert 500m pace (s/500m) to speed (0.01 km/h) when present
        val speedX100 = pace500mSec?.takeIf { it > 0 }?.let { (180_000 / it).coerceAtLeast(0) }
        val paceKmSec = pace500mSec?.takeIf { it > 0 }?.times(2)

        return FtmsSample(
            machineType = FtmsMachineType.ROWER,
            moreData = moreData,
            speedKmhX100 = speedX100,
            totalDistanceMeters = distance,
            instantPaceSecPerKm = paceKmSec,
            totalEnergyKcal = energy,
            heartRateBpm = hr,
            elapsedTimeSec = elapsed,
            cadenceRpmOrSpm = strokeRate,
            strokeRateSpm = strokeRate,
            instantPowerWatts = power,
            resistanceLevel = resistance,
        )
    }

    /** FTMS 0x2AD2 Indoor Bike Data (16-bit flags). */
    fun decodeIndoorBikeData(bytes: ByteArray): FtmsSample? {
        if (bytes.size < 2) return null
        val flags = u16(bytes, 0)
        var cursor = 2
        val moreData = (flags and 0x0001) != 0

        var speed: Int? = null
        var cadenceRpm: Int? = null
        var distance: Int? = null
        var resistance: Int? = null
        var power: Int? = null
        var energy: Int? = null
        var hr: Int? = null
        var elapsed: Int? = null

        if (!moreData && cursor + 2 <= bytes.size) {
            speed = u16(bytes, cursor)
            cursor += 2
        }
        if ((flags and 0x0002) != 0) cursor += 2
        if ((flags and 0x0004) != 0) {
            if (cursor + 2 <= bytes.size) cadenceRpm = u16(bytes, cursor) / 2 // 0.5 rpm
            cursor += 2
        }
        if ((flags and 0x0008) != 0) cursor += 2
        if ((flags and 0x0010) != 0) {
            if (cursor + 3 <= bytes.size) distance = u24(bytes, cursor)
            cursor += 3
        }
        if ((flags and 0x0020) != 0) {
            if (cursor + 2 <= bytes.size) resistance = s16(bytes, cursor)
            cursor += 2
        }
        if ((flags and 0x0040) != 0) {
            if (cursor + 2 <= bytes.size) power = s16(bytes, cursor)
            cursor += 2
        }
        if ((flags and 0x0080) != 0) cursor += 2
        if ((flags and 0x0100) != 0) {
            if (cursor + 2 <= bytes.size) {
                val rawTotal = u16(bytes, cursor)
                if (rawTotal != ENERGY_NOT_AVAILABLE) energy = rawTotal
            }
            cursor += 5
        }
        if ((flags and 0x0200) != 0) {
            if (cursor + 1 <= bytes.size) {
                val bpm = u8(bytes, cursor)
                if (bpm > 0) hr = bpm
            }
            cursor += 1
        }
        if ((flags and 0x0400) != 0) cursor += 1
        if ((flags and 0x0800) != 0) {
            if (cursor + 2 <= bytes.size) elapsed = u16(bytes, cursor)
        }

        return FtmsSample(
            machineType = FtmsMachineType.INDOOR_BIKE,
            moreData = moreData,
            speedKmhX100 = speed,
            totalDistanceMeters = distance,
            totalEnergyKcal = energy,
            heartRateBpm = hr,
            elapsedTimeSec = elapsed,
            cadenceRpmOrSpm = cadenceRpm,
            instantPowerWatts = power,
            resistanceLevel = resistance,
        )
    }

    /** Bluetooth SIG 0x2A37 Heart Rate Measurement parser. */
    fun decodeHrMeasurement(bytes: ByteArray): Int? {
        if (bytes.size < 2) return null
        val flags = u8(bytes, 0)
        val is16Bit = (flags and 0x01) != 0
        val hr = if (is16Bit) {
            if (bytes.size < 3) return null
            u16(bytes, 1)
        } else {
            u8(bytes, 1)
        }
        return hr.takeIf { it in 35..230 }
    }

    /** Bluetooth SIG 0x2A63 Cycling Power Measurement fallback for indoor bikes. */
    fun decodeCyclingPowerMeasurement(bytes: ByteArray): FtmsSample? {
        if (bytes.size < 4) return null
        val power = s16(bytes, 2).coerceAtLeast(0)
        return FtmsSample(
            machineType = FtmsMachineType.INDOOR_BIKE,
            moreData = false,
            instantPowerWatts = power,
        )
    }

    data class CscMeasurementState(
        val wheelRevs: Long? = null,
        val wheelEventTime1024: Int? = null,
        val crankRevs: Int? = null,
        val crankEventTime1024: Int? = null,
    )

    data class CscDecodeResult(
        val sample: FtmsSample,
        val state: CscMeasurementState,
    )

    /** Bluetooth SIG 0x2A5B Cycling Speed and Cadence (CSC) Measurement fallback. */
    fun decodeCscMeasurement(
        bytes: ByteArray,
        prevState: CscMeasurementState? = null,
        wheelCircumferenceMm: Int = 2105,
    ): CscDecodeResult? {
        if (bytes.isEmpty()) return null
        val flags = u8(bytes, 0)
        var cursor = 1

        var newWheelRevs: Long? = prevState?.wheelRevs
        var newWheelTime: Int? = prevState?.wheelEventTime1024
        var speedKmhX100: Int? = null
        if ((flags and 0x01) != 0) {
            if (cursor + 6 > bytes.size) return null
            val revs = u32(bytes, cursor)
            val time1024 = u16(bytes, cursor + 4)
            cursor += 6
            val prevRevs = prevState?.wheelRevs
            val prevTime = prevState?.wheelEventTime1024
            if (prevRevs != null && prevTime != null && revs >= prevRevs) {
                val dt1024 = (time1024 - prevTime) and 0xFFFF
                if (dt1024 > 0) {
                    val dtSec = dt1024 / 1024.0
                    val meters = ((revs - prevRevs) * wheelCircumferenceMm) / 1000.0
                    val kmh = (meters / dtSec) * 3.6
                    speedKmhX100 = (kmh * 100.0).toInt().coerceIn(0, 10_000)
                }
            }
            newWheelRevs = revs
            newWheelTime = time1024
        }

        var newCrankRevs: Int? = prevState?.crankRevs
        var newCrankTime: Int? = prevState?.crankEventTime1024
        var cadenceRpm: Int? = null
        if ((flags and 0x02) != 0) {
            if (cursor + 4 > bytes.size) return null
            val revs = u16(bytes, cursor)
            val time1024 = u16(bytes, cursor + 2)
            val prevRevs = prevState?.crankRevs
            val prevTime = prevState?.crankEventTime1024
            if (prevRevs != null && prevTime != null) {
                val dRevs = (revs - prevRevs) and 0xFFFF
                val dt1024 = (time1024 - prevTime) and 0xFFFF
                if (dt1024 > 0 && dRevs in 0..30) {
                    val dtMin = dt1024 / (1024.0 * 60.0)
                    cadenceRpm = (dRevs / dtMin).toInt().coerceIn(0, 220)
                }
            }
            newCrankRevs = revs
            newCrankTime = time1024
        }

        return CscDecodeResult(
            sample = FtmsSample(
                machineType = FtmsMachineType.INDOOR_BIKE,
                moreData = false,
                speedKmhX100 = speedKmhX100,
                cadenceRpmOrSpm = cadenceRpm,
            ),
            state = CscMeasurementState(
                wheelRevs = newWheelRevs,
                wheelEventTime1024 = newWheelTime,
                crankRevs = newCrankRevs,
                crankEventTime1024 = newCrankTime,
            ),
        )
    }

    private fun u8(bytes: ByteArray, off: Int): Int = bytes[off].toInt() and 0xFF

    private fun u16(bytes: ByteArray, off: Int): Int =
        (bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8)

    private fun u32(bytes: ByteArray, off: Int): Long =
        (bytes[off].toLong() and 0xFF) or
            ((bytes[off + 1].toLong() and 0xFF) shl 8) or
            ((bytes[off + 2].toLong() and 0xFF) shl 16) or
            ((bytes[off + 3].toLong() and 0xFF) shl 24)

    private fun s16(bytes: ByteArray, off: Int): Int {
        val raw = u16(bytes, off)
        return if ((raw and 0x8000) != 0) raw - 0x10000 else raw
    }

    private fun u24(bytes: ByteArray, off: Int): Int =
        (bytes[off].toInt() and 0xFF) or
            ((bytes[off + 1].toInt() and 0xFF) shl 8) or
            ((bytes[off + 2].toInt() and 0xFF) shl 16)
}
