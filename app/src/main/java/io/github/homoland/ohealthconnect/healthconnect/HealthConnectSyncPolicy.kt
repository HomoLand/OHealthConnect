package io.github.homoland.ohealthconnect.healthconnect

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

internal object HealthConnectSyncPolicy {
    const val DAY_MS = 24L * 60 * 60 * 1000L
    const val DEFAULT_LOOKBACK_DAYS = 30
    const val MIN_LOOKBACK_DAYS = 1
    const val MAX_LOOKBACK_DAYS = 3650
    val PRESET_LOOKBACK_DAYS = listOf(30, 90, 180, 365)
    const val MAX_QUERY_CHUNK_MS = 30L * DAY_MS

    const val INITIAL_LOOKBACK_MS = DEFAULT_LOOKBACK_DAYS * DAY_MS
    const val DELAYED_METRIC_OVERLAP_MS = 48L * 60 * 60 * 1000L
    const val HIGH_FREQ_METRIC_OVERLAP_MS = 24L * 60 * 60 * 1000L

    fun clampLookbackDays(days: Int): Int = days.coerceIn(MIN_LOOKBACK_DAYS, MAX_LOOKBACK_DAYS)

    fun lookbackMsForDays(days: Int): Long = clampLookbackDays(days) * DAY_MS

    fun chunkRange(
        startMs: Long,
        endMs: Long,
        chunkMs: Long = MAX_QUERY_CHUNK_MS,
    ): List<Pair<Long, Long>> {
        if (endMs < startMs || endMs <= 0L) return emptyList()
        val safeStart = startMs.coerceAtLeast(0L)
        val step = chunkMs.coerceAtLeast(1L)
        val out = mutableListOf<Pair<Long, Long>>()
        var cursor = safeStart
        while (cursor <= endMs) {
            val chunkEnd = minOf(endMs, if (cursor > Long.MAX_VALUE - step) endMs else cursor + step)
            out += cursor to chunkEnd
            if (chunkEnd >= endMs) break
            cursor = chunkEnd + 1L
        }
        return out
    }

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
