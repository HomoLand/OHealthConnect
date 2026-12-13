package io.github.homoland.ohealthconnect.device.ftms

import io.github.homoland.ohealthconnect.BridgeFormat
import kotlin.math.roundToInt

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

data class FtmsFeatureSet(
    val machineFeatures: Long,
    val targetSettingFeatures: Long,
) {
    val supportsCadence: Boolean get() = (machineFeatures and (1L shl 1)) != 0L
    val supportsTotalDistance: Boolean get() = (machineFeatures and (1L shl 2)) != 0L
    val supportsInclination: Boolean get() = (machineFeatures and (1L shl 3)) != 0L
    val supportsElevationGain: Boolean get() = (machineFeatures and (1L shl 4)) != 0L
    val supportsPace: Boolean get() = (machineFeatures and (1L shl 5)) != 0L
    val supportsStepCount: Boolean get() = (machineFeatures and (1L shl 6)) != 0L
    val supportsResistanceLevel: Boolean get() = (machineFeatures and (1L shl 7)) != 0L
    val supportsExpendedEnergy: Boolean get() = (machineFeatures and (1L shl 9)) != 0L
    val supportsHeartRate: Boolean get() = (machineFeatures and (1L shl 10)) != 0L
    val supportsElapsedTime: Boolean get() = (machineFeatures and (1L shl 12)) != 0L
    val supportsPower: Boolean get() = (machineFeatures and (1L shl 14)) != 0L
}

data class FtmsTrainingStatus(
    val flags: Int,
    val statusCode: Int,
    val statusName: String,
    val statusString: String?,
) {
    val isActiveWorkout: Boolean get() = statusCode in 0x02..0x0D
    val isIdleOrPost: Boolean get() = statusCode == 0x01 || statusCode == 0x0E || statusCode == 0x0F
}

enum class FtmsMachineStatusKind {
    RESET,
    STOPPED_BY_USER,
    PAUSED_BY_USER,
    STOPPED_BY_SAFETY_KEY,
    STARTED_OR_RESUMED,
    TARGET_CHANGED,
    SPIN_DOWN_STATUS,
    CONTROL_PERMISSION_LOST,
    UNKNOWN,
}

data class FtmsMachineStatus(
    val opcode: Int,
    val param: Int?,
    val kind: FtmsMachineStatusKind,
    val isShortPauseQuirk: Boolean = false,
)

/** Strict little-endian Bluetooth SIG FTMS 1.0 and BLE HRS 1.0 frame decoder. */
object FtmsPayloadDecoder {
    private const val U8_NOT_AVAILABLE = 0xFF
    private const val U16_NOT_AVAILABLE = 0xFFFF
    private const val S16_NOT_AVAILABLE = 0x7FFF
    private const val U24_NOT_AVAILABLE = 0xFFFFFF
    private const val ENERGY_NOT_AVAILABLE = U16_NOT_AVAILABLE

    fun decode(machineType: FtmsMachineType, bytes: ByteArray): FtmsSample? = when (machineType) {
        FtmsMachineType.TREADMILL -> decodeTreadmillData(bytes)
        FtmsMachineType.CROSS_TRAINER -> decodeCrossTrainerData(bytes)
        FtmsMachineType.STEP_CLIMBER -> decodeStepClimberData(bytes)
        FtmsMachineType.STAIR_CLIMBER -> decodeStairClimberData(bytes)
        FtmsMachineType.ROWER -> decodeRowerData(bytes)
        FtmsMachineType.INDOOR_BIKE -> decodeIndoorBikeData(bytes)
        FtmsMachineType.UNKNOWN -> decodeTreadmillData(bytes)
    }

    /** FTMS 0x2ACC Fitness Machine Feature (4B Machine Features + 4B Target Setting Features). */
    fun decodeFitnessMachineFeature(bytes: ByteArray): FtmsFeatureSet? {
        if (bytes.size < 8) return null
        return FtmsFeatureSet(
            machineFeatures = u32(bytes, 0),
            targetSettingFeatures = u32(bytes, 4),
        )
    }

    /** FTMS 0x2AD3 Training Status (1B flags + 1B status code + optional UTF-8 string). */
    fun decodeTrainingStatus(bytes: ByteArray): FtmsTrainingStatus? {
        if (bytes.size < 2) return null
        val flags = u8(bytes, 0)
        val code = u8(bytes, 1)
        val statusName = when (code) {
            0x00 -> "OTHER"
            0x01 -> "IDLE"
            0x02 -> "WARMING_UP"
            0x03 -> "LOW_INTENSITY_INTERVAL"
            0x04 -> "HIGH_INTENSITY_INTERVAL"
            0x05 -> "RECOVERY_INTERVAL"
            0x06 -> "ISOMETRIC"
            0x07 -> "HEART_RATE_CONTROL"
            0x08 -> "FITNESS_TEST"
            0x09 -> "SPEED_OUTSIDE_CONTROL_LOW"
            0x0A -> "SPEED_OUTSIDE_CONTROL_HIGH"
            0x0B -> "COOL_DOWN"
            0x0C -> "WATT_CONTROL"
            0x0D -> "MANUAL_MODE"
            0x0E -> "PRE_WORKOUT"
            0x0F -> "POST_WORKOUT"
            else -> "RESERVED_0x%02X".format(code)
        }
        val statusString = if ((flags and 0x01) != 0 && bytes.size > 2) {
            String(bytes, 2, bytes.size - 2, Charsets.UTF_8).trimEnd('\u0000').ifEmpty { null }
        } else {
            null
        }
        return FtmsTrainingStatus(
            flags = flags,
            statusCode = code,
            statusName = statusName,
            statusString = statusString,
        )
    }

    /** FTMS 0x2ADA Fitness Machine Status (§4.17 opcodes + LF 1-byte pause quirk). */
    fun decodeMachineStatus(bytes: ByteArray): FtmsMachineStatus? {
        if (bytes.isEmpty()) return null
        val opcode = u8(bytes, 0)
        val param = if (bytes.size >= 2) u8(bytes, 1) else null
        return when (opcode) {
            0x01 -> FtmsMachineStatus(opcode, param, FtmsMachineStatusKind.RESET)
            0x02 -> when (param) {
                0x01 -> FtmsMachineStatus(opcode, param, FtmsMachineStatusKind.STOPPED_BY_USER)
                0x02 -> FtmsMachineStatus(opcode, param, FtmsMachineStatusKind.PAUSED_BY_USER)
                null -> FtmsMachineStatus(opcode, null, FtmsMachineStatusKind.PAUSED_BY_USER, isShortPauseQuirk = true)
                else -> FtmsMachineStatus(opcode, param, FtmsMachineStatusKind.UNKNOWN)
            }
            0x03 -> FtmsMachineStatus(opcode, param, FtmsMachineStatusKind.STOPPED_BY_SAFETY_KEY)
            0x04 -> FtmsMachineStatus(opcode, param, FtmsMachineStatusKind.STARTED_OR_RESUMED)
            in 0x05..0x13, 0x15 -> FtmsMachineStatus(opcode, param, FtmsMachineStatusKind.TARGET_CHANGED)
            0x14 -> FtmsMachineStatus(opcode, param, FtmsMachineStatusKind.SPIN_DOWN_STATUS)
            0xFF -> FtmsMachineStatus(opcode, param, FtmsMachineStatusKind.CONTROL_PERMISSION_LOST)
            else -> FtmsMachineStatus(opcode, param, FtmsMachineStatusKind.UNKNOWN)
        }
    }

    /**
     * FTMS 0x2ACD Treadmill Data.
     * Note Bit 0 (More Data) is inverted: 0 => Instantaneous Speed IS present; 1 => NOT present.
     */
    fun decodeTreadmillData(bytes: ByteArray): FtmsSample? {
        if (bytes.size < 2) return null
        val c = FtmsByteCursor(bytes, start = 2)
        val flags = u16(bytes, 0)
        val moreData = (flags and 0x0001) != 0

        val speed = if (!moreData) c.readU16OrNull() else null
        val avgSpeed = if ((flags and 0x0002) != 0) c.readU16OrNull() else null
        val distance = if ((flags and 0x0004) != 0) c.readU24OrNull() else null
        val incline = if ((flags and 0x0008) != 0) c.readS16OrNull() else null
        val rampAngle = if ((flags and 0x0008) != 0) c.readS16OrNull() else null
        val posElev = if ((flags and 0x0010) != 0) c.readU16OrNull()?.let { (it + 5) / 10 } else null
        val negElev = if ((flags and 0x0010) != 0) c.readU16OrNull()?.let { (it + 5) / 10 } else null

        val lfTwoBytePace = ((flags and 0x0060) != 0) &&
            bytes.size == expectedTreadmillLength(flags, paceByteWidth = 2) &&
            bytes.size != expectedTreadmillLength(flags, paceByteWidth = 1)
        val paceWidth = if (lfTwoBytePace) 2 else 1

        val paceSecKm = if ((flags and 0x0020) != 0) {
            if (lfTwoBytePace) {
                // Life Fitness FTMTreadmillData quirk: uint16 sec/500m => *2 sec/km
                c.readU16OrNull()?.takeIf { it > 0 }?.times(2)
            } else {
                // Instantaneous Pace: uint8 in 0.1 km/min => sec/km = 600.0 / raw
                c.readU8OrNull()?.takeIf { it > 0 }?.let { (600.0 / it).roundToInt() }
            }
        } else {
            null
        }
        if ((flags and 0x0040) != 0) c.skip(paceWidth)
        val energy = if ((flags and 0x0080) != 0) c.readExpendedEnergyOrNull() else null
        val hr = if ((flags and 0x0100) != 0) c.readHeartRateOrNull() else null
        if ((flags and 0x0200) != 0) c.skip(1)
        val elapsed = if ((flags and 0x0400) != 0) c.readU16OrNull() else null
        if ((flags and 0x0800) != 0) c.skip(2)
        val power = if ((flags and 0x1000) != 0) {
            c.skip(2) // Belt Force
            c.readNonNegS16OrNull()
        } else {
            null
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
        val c = FtmsByteCursor(bytes, start = 3)
        val moreData = (flags and 0x0001) != 0

        val speed = if (!moreData) c.readU16OrNull() else null
        val avgSpeed = if ((flags and 0x0002) != 0) c.readU16OrNull() else null
        val distance = if ((flags and 0x0004) != 0) c.readU24OrNull() else null
        val stepPerMin = if ((flags and 0x0008) != 0) {
            c.readU16OrNull().also { c.skip(2) } // + Avg Step Rate
        } else {
            null
        }
        val strideCount = if ((flags and 0x0010) != 0) c.readU16OrNull()?.div(10) else null
        val posElev = if ((flags and 0x0020) != 0) c.readU16OrNull() else null
        val negElev = if ((flags and 0x0020) != 0) c.readU16OrNull() else null
        val incline = if ((flags and 0x0040) != 0) c.readS16OrNull() else null
        val rampAngle = if ((flags and 0x0040) != 0) c.readS16OrNull() else null
        val resistance = if ((flags and 0x0080) != 0) c.readS16OrNull()?.div(10) else null
        val power = if ((flags and 0x0100) != 0) c.readNonNegS16OrNull() else null
        if ((flags and 0x0200) != 0) c.skip(2)
        val energy = if ((flags and 0x0400) != 0) c.readExpendedEnergyOrNull() else null
        val hr = if ((flags and 0x0800) != 0) c.readHeartRateOrNull() else null
        if ((flags and 0x1000) != 0) c.skip(1)
        val elapsed = if ((flags and 0x2000) != 0) c.readU16OrNull() else null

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
            stepCount = strideCount,
        )
    }

    /**
     * FTMS 0x2ACF Step Climber Data (16-bit flags, §4.9.3 Table 4.9).
     * When Bit 0 (More Data) is 0, both Floors (uint16) and Step Count (uint16) are present.
     */
    fun decodeStepClimberData(bytes: ByteArray): FtmsSample? {
        if (bytes.size < 2) return null
        val flags = u16(bytes, 0)
        val c = FtmsByteCursor(bytes, start = 2)
        val moreData = (flags and 0x0001) != 0

        val floors = if (!moreData) c.readU16OrNull() else null
        val steps = if (!moreData) c.readU16OrNull() else null
        val stepPerMin = if ((flags and 0x0002) != 0) c.readU16OrNull() else null
        if ((flags and 0x0004) != 0) c.skip(2)
        val posElev = if ((flags and 0x0008) != 0) c.readU16OrNull() else null
        val energy = if ((flags and 0x0010) != 0) c.readExpendedEnergyOrNull() else null
        val hr = if ((flags and 0x0020) != 0) c.readHeartRateOrNull() else null
        if ((flags and 0x0040) != 0) c.skip(1)
        val elapsed = if ((flags and 0x0080) != 0) c.readU16OrNull() else null

        return FtmsSample(
            machineType = FtmsMachineType.STEP_CLIMBER,
            moreData = moreData,
            positiveElevationGainMeters = posElev,
            totalEnergyKcal = energy,
            heartRateBpm = hr,
            elapsedTimeSec = elapsed,
            cadenceRpmOrSpm = stepPerMin,
            stepCount = steps,
            floorCount = floors,
        )
    }

    /** FTMS 0x2AD0 Stair Climber Data (16-bit flags). */
    fun decodeStairClimberData(bytes: ByteArray): FtmsSample? {
        if (bytes.size < 2) return null
        val flags = u16(bytes, 0)
        val c = FtmsByteCursor(bytes, start = 2)
        val moreData = (flags and 0x0001) != 0

        val floors = if (!moreData) c.readU16OrNull() else null
        val stepPerMin = if ((flags and 0x0002) != 0) c.readU16OrNull() else null
        if ((flags and 0x0004) != 0) c.skip(2)
        val posElev = if ((flags and 0x0008) != 0) c.readU16OrNull() else null
        val steps = if ((flags and 0x0010) != 0) c.readU16OrNull() else null
        val energy = if ((flags and 0x0020) != 0) c.readExpendedEnergyOrNull() else null
        val hr = if ((flags and 0x0040) != 0) c.readHeartRateOrNull() else null
        if ((flags and 0x0080) != 0) c.skip(1)
        val elapsed = if ((flags and 0x0100) != 0) c.readU16OrNull() else null

        return FtmsSample(
            machineType = FtmsMachineType.STAIR_CLIMBER,
            moreData = moreData,
            positiveElevationGainMeters = posElev,
            totalEnergyKcal = energy,
            heartRateBpm = hr,
            elapsedTimeSec = elapsed,
            cadenceRpmOrSpm = stepPerMin,
            stepCount = steps,
            floorCount = floors,
        )
    }

    /** FTMS 0x2AD1 Rower Data (16-bit flags). */
    fun decodeRowerData(bytes: ByteArray): FtmsSample? {
        if (bytes.size < 2) return null
        val flags = u16(bytes, 0)
        val c = FtmsByteCursor(bytes, start = 2)
        val moreData = (flags and 0x0001) != 0

        // Stroke Rate: 0.5 stroke/min resolution; followed by uint16 Stroke Count
        val strokeRate = if (!moreData) c.readU8OrNull()?.div(2) else null
        val strokeCount = if (!moreData) c.readU16OrNull() else null
        if ((flags and 0x0002) != 0) c.skip(1)
        val distance = if ((flags and 0x0004) != 0) c.readU24OrNull() else null
        val pace500mSec = if ((flags and 0x0008) != 0) c.readU16OrNull()?.takeIf { it > 0 } else null
        if ((flags and 0x0010) != 0) c.skip(2)
        val power = if ((flags and 0x0020) != 0) c.readNonNegS16OrNull() else null
        if ((flags and 0x0040) != 0) c.skip(2)
        val resistance = if ((flags and 0x0080) != 0) c.readS16OrNull() else null
        val energy = if ((flags and 0x0100) != 0) c.readExpendedEnergyOrNull() else null
        val hr = if ((flags and 0x0200) != 0) c.readHeartRateOrNull() else null
        if ((flags and 0x0400) != 0) c.skip(1)
        val elapsed = if ((flags and 0x0800) != 0) c.readU16OrNull() else null

        val speedX100 = pace500mSec?.let { (180_000 / it).coerceAtLeast(0) }
        val paceKmSec = pace500mSec?.times(2)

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
            stepCount = strokeCount,
        )
    }

    /** FTMS 0x2AD2 Indoor Bike Data (16-bit flags). */
    fun decodeIndoorBikeData(bytes: ByteArray): FtmsSample? {
        if (bytes.size < 2) return null
        val flags = u16(bytes, 0)
        val c = FtmsByteCursor(bytes, start = 2)
        val moreData = (flags and 0x0001) != 0
        val stdLen = expectedIndoorBikeLength(flags, invertCadenceBit = false)
        val lfLen = expectedIndoorBikeLength(flags, invertCadenceBit = true)
        val lfInvertedCadence = bytes.size == lfLen && bytes.size != stdLen
        val hasInstantCadence = if (lfInvertedCadence) (flags and 0x0004) == 0 else (flags and 0x0004) != 0

        val speed = if (!moreData) c.readU16OrNull() else null
        val avgSpeed = if ((flags and 0x0002) != 0) c.readU16OrNull() else null
        val cadenceRpm = if (hasInstantCadence) c.readU16OrNull()?.div(2) else null
        if ((flags and 0x0008) != 0) c.skip(2)
        val distance = if ((flags and 0x0010) != 0) c.readU24OrNull() else null
        val resistance = if ((flags and 0x0020) != 0) c.readS16OrNull() else null
        val power = if ((flags and 0x0040) != 0) c.readNonNegS16OrNull() else null
        if ((flags and 0x0080) != 0) c.skip(2)
        val energy = if ((flags and 0x0100) != 0) c.readExpendedEnergyOrNull() else null
        val hr = if ((flags and 0x0200) != 0) c.readHeartRateOrNull() else null
        if ((flags and 0x0400) != 0) c.skip(1)
        val elapsed = if ((flags and 0x0800) != 0) c.readU16OrNull() else null

        return FtmsSample(
            machineType = FtmsMachineType.INDOOR_BIKE,
            moreData = moreData,
            speedKmhX100 = speed,
            avgSpeedKmhX100 = avgSpeed,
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
        return hr.takeIf { it in BridgeFormat.VALID_HR_RANGE }
    }

    /** Bluetooth SIG 0x2A63 Cycling Power Measurement fallback for indoor bikes. */
    fun decodeCyclingPowerMeasurement(bytes: ByteArray): FtmsSample? {
        if (bytes.size < 4) return null
        val rawPower = s16(bytes, 2)
        val power = if (rawPower != S16_NOT_AVAILABLE) rawPower.coerceAtLeast(0) else null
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
                } else if (revs == prevRevs) {
                    speedKmhX100 = 0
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
                } else if (dt1024 == 0 && dRevs == 0) {
                    cadenceRpm = 0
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

    private fun expectedTreadmillLength(flags: Int, paceByteWidth: Int): Int {
        var len = 2
        if ((flags and 0x0001) == 0) len += 2
        if ((flags and 0x0002) != 0) len += 2
        if ((flags and 0x0004) != 0) len += 3
        if ((flags and 0x0008) != 0) len += 4
        if ((flags and 0x0010) != 0) len += 4
        if ((flags and 0x0020) != 0) len += paceByteWidth
        if ((flags and 0x0040) != 0) len += paceByteWidth
        if ((flags and 0x0080) != 0) len += 5
        if ((flags and 0x0100) != 0) len += 1
        if ((flags and 0x0200) != 0) len += 1
        if ((flags and 0x0400) != 0) len += 2
        if ((flags and 0x0800) != 0) len += 2
        if ((flags and 0x1000) != 0) len += 4
        return len
    }

    private fun expectedIndoorBikeLength(flags: Int, invertCadenceBit: Boolean): Int {
        var len = 2
        if ((flags and 0x0001) == 0) len += 2
        if ((flags and 0x0002) != 0) len += 2
        val cadencePresent = if (invertCadenceBit) (flags and 0x0004) == 0 else (flags and 0x0004) != 0
        if (cadencePresent) len += 2
        if ((flags and 0x0008) != 0) len += 2
        if ((flags and 0x0010) != 0) len += 3
        if ((flags and 0x0020) != 0) len += 2
        if ((flags and 0x0040) != 0) len += 2
        if ((flags and 0x0080) != 0) len += 2
        if ((flags and 0x0100) != 0) len += 5
        if ((flags and 0x0200) != 0) len += 1
        if ((flags and 0x0400) != 0) len += 1
        if ((flags and 0x0800) != 0) len += 2
        if ((flags and 0x1000) != 0) len += 2
        return len
    }

    private class FtmsByteCursor(
        private val bytes: ByteArray,
        start: Int = 0,
    ) {
        var pos: Int = start
            private set
        var truncated: Boolean = false
            private set

        private fun consume(count: Int): Int? {
            if (truncated || pos + count > bytes.size) {
                truncated = true
                return null
            }
            val off = pos
            pos += count
            return off
        }

        fun skip(count: Int) {
            if (truncated) return
            if (pos + count > bytes.size) {
                truncated = true
            } else {
                pos += count
            }
        }

        fun readU8OrNull(): Int? {
            val off = consume(1) ?: return null
            val raw = u8(bytes, off)
            return raw.takeIf { it != U8_NOT_AVAILABLE }
        }

        fun readU16OrNull(): Int? {
            val off = consume(2) ?: return null
            val raw = u16(bytes, off)
            return raw.takeIf { it != U16_NOT_AVAILABLE }
        }

        fun readS16OrNull(): Int? {
            val off = consume(2) ?: return null
            val raw = s16(bytes, off)
            return raw.takeIf { it != S16_NOT_AVAILABLE }
        }

        fun readNonNegS16OrNull(): Int? = readS16OrNull()?.takeIf { it >= 0 }

        fun readU24OrNull(): Int? {
            val off = consume(3) ?: return null
            val raw = u24(bytes, off)
            return raw.takeIf { it != U24_NOT_AVAILABLE }
        }

        fun readExpendedEnergyOrNull(): Int? {
            if (truncated) return null
            val total = if (pos + 2 <= bytes.size) {
                u16(bytes, pos).takeIf { it != ENERGY_NOT_AVAILABLE }
            } else {
                null
            }
            skip(5)
            return total
        }

        fun readHeartRateOrNull(): Int? = readU8OrNull()?.takeIf { it > 0 }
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
