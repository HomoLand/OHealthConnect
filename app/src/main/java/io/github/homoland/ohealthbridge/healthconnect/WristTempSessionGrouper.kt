package io.github.homoland.ohealthbridge.healthconnect

import java.time.Instant
import java.time.ZoneId
import kotlin.math.round

internal data class WristTempPoint(
    val timestampMs: Long,
    val valueCentiC: Int,
    val baseLineCentiC: Int,
    val deviceModel: String?,
)

internal data class WristTempDelta(
    val timestampMs: Long,
    val deltaCelsius: Double,
)

internal data class WristTempSession(
    val startTimeMs: Long,
    val endTimeMs: Long,
    val zoneOffsetSeconds: Int,
    val baselineCelsius: Double,
    val deltas: List<WristTempDelta>,
    val deviceModel: String?,
)

internal object WristTempSessionGrouper {
    private const val MAX_GAP_MS = 2 * 60 * 60 * 1000L
    private const val SINGLE_POINT_MIN_SPAN_MS = 60_000L

    fun group(
        points: List<WristTempPoint>,
        zoneOffsetProvider: (Long) -> Int = { ts ->
            ZoneId.systemDefault().rules.getOffset(Instant.ofEpochMilli(ts)).totalSeconds
        },
    ): List<WristTempSession> {
        val valid = points
            .asSequence()
            .filter {
                it.timestampMs > 0L &&
                    it.valueCentiC in 2000..4500 &&
                    it.baseLineCentiC in 2000..4500
            }
            .sortedBy { it.timestampMs }
            .distinctBy { it.timestampMs }
            .toList()
        if (valid.isEmpty()) return emptyList()

        val sessions = mutableListOf<WristTempSession>()
        val current = mutableListOf<WristTempPoint>()

        fun flush() {
            if (current.isEmpty()) return
            val first = current.first()
            val last = current.last()
            val startMs = first.timestampMs
            val endMs = if (last.timestampMs > startMs) {
                last.timestampMs
            } else {
                startMs + SINGLE_POINT_MIN_SPAN_MS
            }
            val baselineC = round2(first.baseLineCentiC / 100.0)
            val model = current.firstNotNullOfOrNull { it.deviceModel?.trim()?.takeIf(String::isNotEmpty) }
            sessions += WristTempSession(
                startTimeMs = startMs,
                endTimeMs = endMs,
                zoneOffsetSeconds = zoneOffsetProvider(startMs),
                baselineCelsius = baselineC,
                deltas = current.map { pt ->
                    WristTempDelta(
                        timestampMs = pt.timestampMs,
                        deltaCelsius = round2((pt.valueCentiC - pt.baseLineCentiC) / 100.0),
                    )
                },
                deviceModel = model,
            )
            current.clear()
        }

        for (pt in valid) {
            val prev = current.lastOrNull()
            if (prev == null) {
                current += pt
            } else if (pt.timestampMs - prev.timestampMs <= MAX_GAP_MS && pt.baseLineCentiC == prev.baseLineCentiC) {
                current += pt
            } else {
                flush()
                current += pt
            }
        }
        flush()
        return sessions
    }

    private fun round2(v: Double): Double = round(v * 100.0) / 100.0
}
