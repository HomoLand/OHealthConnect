package io.github.homoland.ohealthconnect

import java.util.Locale

/** Shared formatting and validation helpers reused across device drivers, FTMS, and hooks. */
object BridgeFormat {
    val VALID_HR_RANGE: IntRange = 35..230

    fun normalizeMac(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val hex = raw.trim().replace(":", "").replace("-", "").uppercase(Locale.US)
        if (hex.length != 12 || !hex.all { it in '0'..'9' || it in 'A'..'F' }) return null
        return hex.chunked(2).joinToString(":")
    }

    fun normalizeMacKey(raw: String): String =
        normalizeMac(raw) ?: raw.trim().uppercase(Locale.ROOT)

    fun macSuffix(mac: String): String =
        normalizeMac(mac)?.takeLast(5) ?: "00:00"

    fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }
}
