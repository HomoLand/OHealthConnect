package io.github.homoland.ohealthconnect.healthconnect

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

internal object HealthConnectSyncPolicy {
    const val INITIAL_LOOKBACK_MS = 30L * 24 * 60 * 60 * 1000L
    const val DELAYED_METRIC_OVERLAP_MS = 48L * 60 * 60 * 1000L
    const val HIGH_FREQ_METRIC_OVERLAP_MS = 24L * 60 * 60 * 1000L

    fun computeWindowStart(
        storedWatermarkMs: Long,
        nowMs: Long,
        overlapMs: Long,
        fullBackfill: Boolean = false,
        initialLookbackMs: Long = INITIAL_LOOKBACK_MS,
    ): Long {
        val floorMs = maxOf(0L, nowMs - initialLookbackMs)
        if (fullBackfill || storedWatermarkMs <= 0L) return floorMs
        val clamped = minOf(storedWatermarkMs, nowMs)
        return maxOf(floorMs, clamped - overlapMs)
    }

    fun nextWatermark(
        storedWatermarkMs: Long,
        maxObservedRecordTsMs: Long?,
        nowMs: Long,
    ): Long {
        val observed = maxObservedRecordTsMs ?: return storedWatermarkMs
        if (observed <= 0L) return storedWatermarkMs
        return maxOf(storedWatermarkMs, minOf(observed, nowMs))
    }

    fun parseWatermarks(raw: String?): MutableMap<String, Long> {
        val out = LinkedHashMap<String, Long>()
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return out
        runCatching {
            val obj = JSONObject(text)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key.isBlank()) continue
                val value = obj.optLong(key, 0L)
                if (value > 0L) {
                    out[key] = value
                }
            }
        }
        return out
    }

    fun encodeWatermarks(map: Map<String, Long>): String {
        val obj = JSONObject()
        for ((key, value) in map) {
            if (key.isNotBlank() && value > 0L) {
                obj.put(key, value)
            }
        }
        return obj.toString()
    }

    fun snapToLocalNoon(
        timestampMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long {
        if (timestampMs <= 0L) return 0L
        val zdt = Instant.ofEpochMilli(timestampMs).atZone(zoneId)
        val noonDate = if (zdt.hour < 12) zdt.toLocalDate().minusDays(1) else zdt.toLocalDate()
        return noonDate.atTime(12, 0).atZone(zoneId).toInstant().toEpochMilli().coerceAtLeast(0L)
    }
}
