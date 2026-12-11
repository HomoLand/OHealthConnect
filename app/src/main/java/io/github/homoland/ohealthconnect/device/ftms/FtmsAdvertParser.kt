package io.github.homoland.ohealthconnect.device.ftms

import android.bluetooth.le.ScanRecord
import android.os.ParcelUuid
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
        val typeBitmap = if (ftmsServiceData != null && ftmsServiceData.size >= 3) {
            (ftmsServiceData[1].toInt() and 0xFF) or ((ftmsServiceData[2].toInt() and 0xFF) shl 8)
        } else {
            0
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
        if (trimmed.length != 18 || !LIFE_FITNESS_NAME_REGEX.matches(trimmed)) return null
        return when (trimmed.takeLast(3).toIntOrNull()) {
            202 -> FtmsMachineType.CROSS_TRAINER
            203, 204, 205 -> FtmsMachineType.INDOOR_BIKE
            128, 201 -> FtmsMachineType.TREADMILL
            else -> null
        }
    }

    fun decodeMachineTypeBitmap(bitmap: Int, nameHint: String? = null): FtmsMachineType = when {
        (bitmap and 0x0001) != 0 -> FtmsMachineType.TREADMILL
        (bitmap and 0x0002) != 0 -> FtmsMachineType.CROSS_TRAINER
        (bitmap and 0x000C) != 0 -> FtmsMachineType.STAIR_CLIMBER // bit 2 Step Climber or bit 3 Stair Climber
        (bitmap and 0x0010) != 0 -> FtmsMachineType.ROWER
        (bitmap and 0x0020) != 0 -> FtmsMachineType.INDOOR_BIKE
        else -> inferFromLifeFitnessCsafeSuffix(nameHint) ?: inferFromName(nameHint)
    }

    private fun inferFromName(nameHint: String?): FtmsMachineType {
        val lower = nameHint?.lowercase(Locale.US) ?: return FtmsMachineType.TREADMILL
        return when {
            "ellip" in lower || "cross" in lower -> FtmsMachineType.CROSS_TRAINER
            "stair" in lower || "climb" in lower || "step" in lower -> FtmsMachineType.STAIR_CLIMBER
            "row" in lower -> FtmsMachineType.ROWER
            "bike" in lower || "cycl" in lower || "spin" in lower -> FtmsMachineType.INDOOR_BIKE
            else -> FtmsMachineType.TREADMILL
        }
    }

    fun detectVendor(name: String?, serviceUuids: List<UUID> = emptyList()): FtmsVendor {
        if (serviceUuids.any { it == FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE || it == FtmsUuids.LIFE_FITNESS_SERVICE }) {
            return FtmsVendor.LIFE_FITNESS
        }
        val trimmed = name?.trim().orEmpty()
        if (LIFE_FITNESS_NAME_REGEX.matches(trimmed)) return FtmsVendor.LIFE_FITNESS
        val lower = trimmed.lowercase(Locale.US)
        if ("life fitness" in lower || "lifefitness" in lower) return FtmsVendor.LIFE_FITNESS
        return FtmsVendor.GENERIC
    }

    fun normalizeMac(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val hex = raw.trim().replace(":", "").replace("-", "").uppercase(Locale.US)
        if (hex.length != 12 || !hex.all { it in '0'..'9' || it in 'A'..'F' }) return null
        return hex.chunked(2).joinToString(":")
    }

    fun macSuffix(mac: String): String {
        val normalized = normalizeMac(mac) ?: return "00:00"
        return normalized.takeLast(5)
    }
}
