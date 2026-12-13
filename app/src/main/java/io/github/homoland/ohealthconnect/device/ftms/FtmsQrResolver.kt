package io.github.homoland.ohealthconnect.device.ftms

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

data class FtmsQrTarget(
    val mac: String?,
    val vendor: FtmsVendor,
    val machineTypeHint: FtmsMachineType? = null,
    val displayName: String? = null,
    val consoleIdentifier: String? = null,
    val rawBluetoothClassicMac: String? = null,
)

/** Parses Life Fitness Halo QR URLs and explicit FTMS deep-links into a target BLE MAC or console identifier. */
object FtmsQrResolver {
    private val BARE_HEX_12 = Regex("^[0-9A-Fa-f]{12}$")

    fun resolve(raw: String?): FtmsQrTarget? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI(trimmed.replace(" ", "%20")) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        val host = uri.host?.lowercase(Locale.US).orEmpty()
        val params = parseQuery(uri.rawQuery)

        val isLifeFitnessHost = host == "halo.fitness" ||
            host.endsWith(".halo.fitness") ||
            host == "lfconnect.com" ||
            host.endsWith(".lfconnect.com") ||
            host == "lifefitness.com" ||
            host.endsWith(".lifefitness.com") ||
            host == "lifefitnessconnect.com" ||
            host.endsWith(".lifefitnessconnect.com")
        if ((scheme == "https" || scheme == "http") && isLifeFitnessHost) {
            val typeParam = params["t"]?.trim()?.lowercase(Locale.US)
            if (typeParam != null && typeParam != "c") return null

            val rawA = params["a"]?.trim()?.takeIf { it.isNotEmpty() }
            val rawMacParam = params["mac"]?.trim()?.takeIf { it.isNotEmpty() }
            val rawMac = rawA ?: rawMacParam
            val mac = FtmsAdvertParser.normalizeMac(rawMac)
            val consoleId = params["u"]?.trim()?.takeIf { it.isNotEmpty() }
            if (mac == null && consoleId == null && rawA == null) return null

            val hint = parseTypeHint(params["type"]?.takeIf { it.isNotBlank() } ?: params["kind"]?.takeIf { it.isNotBlank() })
            val label = hint?.labelZh ?: "有氧器材"
            val suffix = when {
                mac != null -> FtmsAdvertParser.macSuffix(mac)
                else -> (consoleId ?: rawA).orEmpty().takeLast(4).uppercase(Locale.US)
            }
            val displayName = if (suffix.isNotEmpty()) {
                "Life Fitness $label ($suffix)"
            } else {
                "Life Fitness $label"
            }
            return FtmsQrTarget(
                mac = mac,
                vendor = FtmsVendor.LIFE_FITNESS,
                machineTypeHint = hint,
                displayName = displayName,
                consoleIdentifier = consoleId,
                rawBluetoothClassicMac = rawA,
            )
        }

        if (scheme == "ftms" || scheme == "ohealth-ftms") {
            val candidate = params["mac"]?.takeIf { it.isNotBlank() }
                ?: params["a"]?.takeIf { it.isNotBlank() }
                ?: uri.rawAuthority?.takeIf { FtmsAdvertParser.normalizeMac(it) != null }
                ?: host.takeIf { BARE_HEX_12.matches(it) }
                ?: uri.path?.trim('/')?.takeIf { BARE_HEX_12.matches(it) }
            val mac = FtmsAdvertParser.normalizeMac(candidate) ?: return null
            val hint = parseTypeHint(params["type"]?.takeIf { it.isNotBlank() } ?: params["kind"]?.takeIf { it.isNotBlank() })
            val label = hint?.labelZh ?: "有氧器材"
            return FtmsQrTarget(
                mac = mac,
                vendor = FtmsVendor.GENERIC,
                machineTypeHint = hint,
                displayName = "FTMS $label (${FtmsAdvertParser.macSuffix(mac)})",
            )
        }

        return null
    }

    /** Matches a scanned BLE device name against LF QR `a=` / `u=` parameters (`WorkoutManager.matchDevice`). */
    fun matchesDeviceName(deviceName: String?, target: FtmsQrTarget): Boolean {
        val lowerName = deviceName?.trim()?.takeIf { it.isNotEmpty() }?.lowercase(Locale.US) ?: return false
        val candidates = buildList {
            target.rawBluetoothClassicMac?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                add(raw.lowercase(Locale.US))
                val compact = raw.replace(":", "").replace("-", "").lowercase(Locale.US)
                if (compact.isNotEmpty()) add(compact)
            }
            target.mac?.let { mac ->
                val compact = mac.replace(":", "").lowercase(Locale.US)
                if (compact.isNotEmpty()) add(compact)
            }
            target.consoleIdentifier?.trim()?.takeIf { it.isNotEmpty() }?.let { uid ->
                add(uid.lowercase(Locale.US))
            }
        }
        return candidates.any { token -> token in lowerName }
    }

    private fun parseTypeHint(raw: String?): FtmsMachineType? = when (raw?.trim()?.lowercase(Locale.US)) {
        "treadmill", "run" -> FtmsMachineType.TREADMILL
        "elliptical", "cross", "crosstrainer" -> FtmsMachineType.CROSS_TRAINER
        "rower", "rowing" -> FtmsMachineType.ROWER
        "bike", "cycling", "indoorbike" -> FtmsMachineType.INDOOR_BIKE
        "step", "stepper", "stepclimber" -> FtmsMachineType.STEP_CLIMBER
        "stair", "climber", "stairclimber" -> FtmsMachineType.STAIR_CLIMBER
        else -> null
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrEmpty()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            val idx = pair.indexOf('=')
            val key = if (idx >= 0) pair.substring(0, idx) else pair
            val value = if (idx >= 0) pair.substring(idx + 1) else ""
            if (key.isNotEmpty()) {
                val decodedKey = runCatching { URLDecoder.decode(key, Charsets.UTF_8.name()) }
                    .getOrDefault(key)
                    .lowercase(Locale.US)
                val decodedVal = runCatching { URLDecoder.decode(value, Charsets.UTF_8.name()) }.getOrDefault(value)
                map[decodedKey] = decodedVal
            }
        }
        return map
    }
}
