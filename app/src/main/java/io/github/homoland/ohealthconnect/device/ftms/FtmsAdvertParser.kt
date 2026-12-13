package io.github.homoland.ohealthconnect.device.ftms

import android.bluetooth.le.ScanRecord
import android.os.ParcelUuid
import io.github.homoland.ohealthconnect.BridgeFormat
import java.util.Locale
import java.util.UUID

data class FtmsAdvertInfo(
    val mac: String,
    val rawName: String?,
    val displayName: String,
    val machineType: FtmsMachineType,
    val vendor: FtmsVendor,
    val rssi: Int,
    val available: Boolean,
)

/** Parses Bluetooth SIG FTMS (`0x1826`) advertisement UUIDs and 3-byte Service Data bitmaps. */
object FtmsAdvertParser {
    private val LIFE_FITNESS_NAME_REGEX = Regex("^LF[0-9A-Fa-f]{6,}$")
    private val LIFE_FITNESS_CSAFE_NAME_REGEX = Regex("^LF.*\\d{3}$", RegexOption.IGNORE_CASE)
    // Synced with all 214 CSAFE model IDs in Life Fitness `LFBleDeviceHelper.e` / `c` / `d`
    private val LF_CSAFE_TREADMILL_IDS = setOf(
        23, 41, 49, 53, 64, 68, 79, 80, 86, 94, 99, 105, 110, 117, 121, 128, 137, 145,
        165, 166, 172, 173, 176, 180, 184, 190, 194, 201, 206, 212, 213, 221, 222, 234,
        238, 242, 262, 265, 266,
    )
    private val LF_CSAFE_CROSS_TRAINER_IDS = setOf(
        16, 24, 25, 26, 43, 50, 54, 57, 58, 59, 65, 69, 72, 74, 75, 76, 81, 83, 87, 88,
        89, 92, 93, 98, 100, 101, 102, 106, 107, 111, 115, 116, 120, 122, 126, 127, 129,
        133, 134, 135, 136, 138, 141, 143, 144, 146, 149, 151, 152, 162, 168, 169, 175,
        179, 183, 187, 188, 191, 195, 202, 207, 210, 216, 219, 220, 227, 228, 237, 241,
        245, 260, 263,
    )
    private val LF_CSAFE_INDOOR_BIKE_IDS = setOf(
        27, 28, 29, 30, 31, 32, 42, 51, 52, 55, 56, 66, 67, 70, 71, 77, 78, 84, 85, 90,
        91, 96, 97, 103, 104, 112, 113, 118, 119, 123, 124, 130, 131, 139, 140, 147, 148,
        160, 161, 163, 164, 170, 171, 177, 178, 181, 182, 185, 186, 192, 193, 196, 197,
        198, 199, 203, 204, 205, 208, 209, 214, 215, 223, 224, 225, 226, 229, 230, 231,
        235, 236, 239, 240, 243, 244, 261, 264, 267, 268,
    )
    private val LF_CSAFE_STAIR_CLIMBER_IDS = setOf(
        10, 13, 20, 44, 45, 60, 61, 62, 63, 73, 82, 95, 108, 109, 114, 125, 132, 142,
        150, 167, 174, 189, 211, 217, 218,
    )

    fun parse(
        mac: String,
        name: String?,
        serviceUuids: List<UUID>,
        ftmsServiceData: ByteArray?,
        rssi: Int,
    ): FtmsAdvertInfo? {
        val hasFtmsUuid = serviceUuids.any { it == FtmsUuids.FTMS_SERVICE }
        val hasLfUuid = serviceUuids.any {
            it == FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE || it == FtmsUuids.LIFE_FITNESS_SERVICE
        }
        val hasBikeSensorUuid = serviceUuids.any {
            it == FtmsUuids.CSC_SERVICE || it == FtmsUuids.CYCLING_POWER_SERVICE
        }
        val vendor = detectVendor(name, serviceUuids)
        if (!hasFtmsUuid && !hasLfUuid && !hasBikeSensorUuid && ftmsServiceData == null && vendor != FtmsVendor.LIFE_FITNESS) {
            return null
        }

        val normalizedMac = normalizeMac(mac) ?: mac.uppercase(Locale.US)
        val available = ftmsServiceData == null || ftmsServiceData.isEmpty() || (ftmsServiceData[0].toInt() and 0x01) != 0
        val typeBitmap = when {
            ftmsServiceData == null || ftmsServiceData.size < 2 -> 0
            ftmsServiceData.size == 2 -> ftmsServiceData[1].toInt() and 0xFF
            else -> (ftmsServiceData[1].toInt() and 0xFF) or ((ftmsServiceData[2].toInt() and 0xFF) shl 8)
        }

        val machineType = resolveMachineType(typeBitmap, name, hasBikeSensorUuid)
        val suffix = macSuffix(normalizedMac)
        val trimmedName = name?.trim()?.takeIf { it.isNotEmpty() }
        val displayName = when {
            vendor == FtmsVendor.LIFE_FITNESS -> "Life Fitness ${machineType.labelZh} ($suffix)"
            trimmedName != null -> "$trimmedName ($suffix)"
            else -> "FTMS ${machineType.labelZh} ($suffix)"
        }

        return FtmsAdvertInfo(
            mac = normalizedMac,
            rawName = trimmedName,
            displayName = displayName,
            machineType = machineType,
            vendor = vendor,
            rssi = rssi,
            available = available,
        )
    }

    fun fromScanRecord(
        mac: String,
        name: String?,
        scanRecord: ScanRecord?,
        rssi: Int,
    ): FtmsAdvertInfo? {
        val uuids = scanRecord?.serviceUuids?.map(ParcelUuid::getUuid).orEmpty()
        val serviceData = scanRecord?.getServiceData(ParcelUuid(FtmsUuids.FTMS_SERVICE))
        val effectiveName = name?.takeIf { it.isNotBlank() } ?: scanRecord?.deviceName
        return parse(mac, effectiveName, uuids, serviceData, rssi)
    }

    private fun resolveMachineType(
        bitmap: Int,
        nameHint: String?,
        hasBikeSensorUuid: Boolean,
    ): FtmsMachineType {
        if ((bitmap and 0x003F) != 0) {
            return decodeMachineTypeBitmap(bitmap, nameHint)
        }
        if (hasBikeSensorUuid) return FtmsMachineType.INDOOR_BIKE
        inferFromLifeFitnessCsafeSuffix(nameHint)?.let { return it }
        return inferFromName(nameHint)
    }

    private fun inferFromLifeFitnessCsafeSuffix(nameHint: String?): FtmsMachineType? {
        val trimmed = nameHint?.trim().orEmpty()
        if (trimmed.length < 5 || !LIFE_FITNESS_CSAFE_NAME_REGEX.matches(trimmed)) return null
        val csafeId = trimmed.takeLast(3).toIntOrNull() ?: return null
        return when (csafeId) {
            in LF_CSAFE_TREADMILL_IDS -> FtmsMachineType.TREADMILL
            in LF_CSAFE_CROSS_TRAINER_IDS -> FtmsMachineType.CROSS_TRAINER
            in LF_CSAFE_INDOOR_BIKE_IDS -> FtmsMachineType.INDOOR_BIKE
            in LF_CSAFE_STAIR_CLIMBER_IDS -> FtmsMachineType.STAIR_CLIMBER
            else -> null
        }
    }

    fun decodeMachineTypeBitmap(bitmap: Int, nameHint: String? = null): FtmsMachineType =
        FtmsMachineType.fromAdvertBitmap(bitmap)
            ?: inferFromLifeFitnessCsafeSuffix(nameHint)
            ?: inferFromName(nameHint)

    private fun inferFromName(nameHint: String?): FtmsMachineType {
        val lower = nameHint?.lowercase(Locale.US) ?: return FtmsMachineType.UNKNOWN
        return when {
            "ellip" in lower || "cross" in lower -> FtmsMachineType.CROSS_TRAINER
            "stair" in lower || "climb" in lower -> FtmsMachineType.STAIR_CLIMBER
            "step" in lower -> FtmsMachineType.STEP_CLIMBER
            "row" in lower -> FtmsMachineType.ROWER
            "bike" in lower || "cycl" in lower || "spin" in lower -> FtmsMachineType.INDOOR_BIKE
            "tread" in lower || "run" in lower || "jog" in lower -> FtmsMachineType.TREADMILL
            else -> FtmsMachineType.UNKNOWN
        }
    }

    fun detectVendor(name: String?, serviceUuids: List<UUID> = emptyList()): FtmsVendor {
        val hasLfUuid = serviceUuids.any {
            it == FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE || it == FtmsUuids.LIFE_FITNESS_SERVICE
        }
        if (hasLfUuid) {
            return FtmsVendor.LIFE_FITNESS
        }
        val hasFtmsUuid = serviceUuids.any { it == FtmsUuids.FTMS_SERVICE }
        val trimmed = name?.trim().orEmpty()
        if (LIFE_FITNESS_NAME_REGEX.matches(trimmed)) return FtmsVendor.LIFE_FITNESS
        if (hasFtmsUuid && trimmed.length >= 5 && LIFE_FITNESS_CSAFE_NAME_REGEX.matches(trimmed)) {
            return FtmsVendor.LIFE_FITNESS
        }
        val lower = trimmed.lowercase(Locale.US)
        if ("life fitness" in lower || "lifefitness" in lower) return FtmsVendor.LIFE_FITNESS
        return FtmsVendor.GENERIC
    }

    fun normalizeMac(raw: String?): String? = BridgeFormat.normalizeMac(raw)

    fun macSuffix(mac: String): String = BridgeFormat.macSuffix(mac)
}
