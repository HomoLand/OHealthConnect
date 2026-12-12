package io.github.homoland.ohealthconnect.device.ftms

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

data class FtmsQrTarget(
    val mac: String,
    val vendor: FtmsVendor,
    val machineTypeHint: FtmsMachineType? = null,
    val displayName: String? = null,
)

/** Parses Life Fitness Halo QR URLs and explicit FTMS deep-links into a target BLE MAC. */
object FtmsQrResolver {
    private val BARE_HEX_12 = Regex("^[0-9A-Fa-f]{12}$")

    fun resolve(raw: String?): FtmsQrTarget? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        val host = uri.host?.lowercase(Locale.US).orEmpty()
        val params = parseQuery(uri.rawQuery)

        val isLifeFitnessHost = host == "halo.fitness" ||
            host.endsWith(".halo.fitness") ||
            host == "lfconnect.com" ||
            host.endsWith(".lfconnect.com")
        if ((scheme == "https" || scheme == "http") && isLifeFitnessHost) {
            val mac = FtmsAdvertParser.normalizeMac(params["a"] ?: params["mac"]) ?: return null
            val hint = parseTypeHint(params["type"])
            val label = hint?.labelZh ?: "有氧器材"
            return FtmsQrTarget(
                mac = mac,
                vendor = FtmsVendor.LIFE_FITNESS,
                machineTypeHint = hint,
                displayName = "Life Fitness $label (${FtmsAdvertParser.macSuffix(mac)})",
            )
        }

        if (scheme == "ftms" || scheme == "ohealth-ftms") {
            val candidate = params["mac"]
                ?: params["a"]
                ?: host.takeIf { BARE_HEX_12.matches(it) }
                ?: uri.path?.trim('/')?.takeIf { BARE_HEX_12.matches(it) }
            val mac = FtmsAdvertParser.normalizeMac(candidate) ?: return null
            val hint = parseTypeHint(params["type"] ?: params["kind"])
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
                val decodedKey = URLDecoder.decode(key, Charsets.UTF_8.name())
                val decodedVal = URLDecoder.decode(value, Charsets.UTF_8.name())
                map[decodedKey] = decodedVal
            }
        }
        return map
    }
}
