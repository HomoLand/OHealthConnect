package io.github.homoland.ohealthconnect.healthconnect

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.round

internal data class WristTempPoint(
    val timestampMs: Long,
    val valueCentiC: Int,
    val baseLineCentiC: Int,
    val deviceModel: String?,
    val confidence: Int = 1,
)

internal data class WristTempGroupedResult(
    val sessions: List<WristTempSession>,
    val supersededStatClientIds: List<String> = emptyList(),
)

internal data class WristTempDailyStat(
    val dateYyyyMmDd: Int,
    val valueCentiC: Int,
    val baselineCentiC: Int,
    val confidence: Int,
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
    private val VALID_TEMP_CENTI_C_RANGE = 1500..4500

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
                    it.valueCentiC in VALID_TEMP_CENTI_C_RANGE &&
                    it.baseLineCentiC in VALID_TEMP_CENTI_C_RANGE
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
            // Health Connect SkinTemperatureRecord requires every delta timestamp strictly within [startTime, endTime).
            val endMs = last.timestampMs + SINGLE_POINT_MIN_SPAN_MS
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

    fun groupWithStats(
        points: List<WristTempPoint>,
        dailyStats: List<WristTempDailyStat>,
        zoneId: ZoneId = ZoneId.systemDefault(),
        zoneOffsetProvider: (Long) -> Int = { ts ->
            zoneId.rules.getOffset(Instant.ofEpochMilli(ts)).totalSeconds
        },
        nowMs: Long = System.currentTimeMillis(),
        minStatDate: LocalDate? = null,
    ): List<WristTempSession> = groupWithStatsDetailed(
        points = points,
        dailyStats = dailyStats,
        zoneId = zoneId,
        zoneOffsetProvider = zoneOffsetProvider,
        nowMs = nowMs,
        minStatDate = minStatDate,
    ).sessions

    fun groupWithStatsDetailed(
        points: List<WristTempPoint>,
        dailyStats: List<WristTempDailyStat>,
        zoneId: ZoneId = ZoneId.systemDefault(),
        zoneOffsetProvider: (Long) -> Int = { ts ->
            zoneId.rules.getOffset(Instant.ofEpochMilli(ts)).totalSeconds
        },
        nowMs: Long = System.currentTimeMillis(),
        minStatDate: LocalDate? = null,
    ): WristTempGroupedResult {
        val dailyBaselines = LinkedHashMap<Int, Int>()
        dailyStats
            .sortedByDescending { it.confidence }
            .forEach { stat ->
                if (stat.confidence > 0 && stat.dateYyyyMmDd > 0 && stat.baselineCentiC in VALID_TEMP_CENTI_C_RANGE) {
                    dailyBaselines.putIfAbsent(stat.dateYyyyMmDd, stat.baselineCentiC)
                }
            }

        val validPoints = points
            .asSequence()
            .filter { it.timestampMs > 0L && it.valueCentiC in VALID_TEMP_CENTI_C_RANGE }
            .sortedWith(compareBy<WristTempPoint> { it.timestampMs }.thenByDescending { it.confidence })
            .distinctBy { it.timestampMs }
            .toList()

        val clusters = mutableListOf<MutableList<WristTempPoint>>()
        var currentCluster = mutableListOf<WristTempPoint>()
        var clusterExplicitBaseline: Int? = null
        for (pt in validPoints) {
            val prev = currentCluster.lastOrNull()
            val ptExplicit = pt.baseLineCentiC.takeIf { it in VALID_TEMP_CENTI_C_RANGE }
            val mismatchBaseline = clusterExplicitBaseline != null && ptExplicit != null && ptExplicit != clusterExplicitBaseline
            if (prev == null) {
                currentCluster += pt
                if (ptExplicit != null) clusterExplicitBaseline = ptExplicit
            } else if (pt.timestampMs - prev.timestampMs <= MAX_GAP_MS && !mismatchBaseline) {
                currentCluster += pt
                if (clusterExplicitBaseline == null && ptExplicit != null) clusterExplicitBaseline = ptExplicit
            } else {
                clusters += currentCluster
                currentCluster = mutableListOf(pt)
                clusterExplicitBaseline = ptExplicit
            }
        }
        if (currentCluster.isNotEmpty()) clusters += currentCluster

        val resolvedPoints = mutableListOf<WristTempPoint>()
        for (cluster in clusters) {
            val explicitBaseline = cluster.firstNotNullOfOrNull { pt ->
                pt.baseLineCentiC.takeIf { it in VALID_TEMP_CENTI_C_RANGE }
            }
            val clusterBaseline = explicitBaseline ?: run {
                val wakeDateTime = Instant.ofEpochMilli(cluster.last().timestampMs).atZone(zoneId).toLocalDateTime()
                val wakeDate = wakeDateTime.toLocalDate()
                if (wakeDateTime.hour >= 18) {
                    dailyBaselines[toYyyyMmDd(wakeDate.plusDays(1))]
                        ?: dailyBaselines[toYyyyMmDd(wakeDate)]
                        ?: dailyBaselines[toYyyyMmDd(wakeDate.minusDays(1))]
                } else {
                    dailyBaselines[toYyyyMmDd(wakeDate)]
                        ?: dailyBaselines[toYyyyMmDd(wakeDate.plusDays(1))]
                        ?: dailyBaselines[toYyyyMmDd(wakeDate.minusDays(1))]
                }
            }
            if (clusterBaseline != null) {
                for (pt in cluster) {
                    resolvedPoints += pt.copy(baseLineCentiC = clusterBaseline)
                }
            }
        }

        val sessions = group(resolvedPoints, zoneOffsetProvider).toMutableList()
        val coveredDates = HashSet<Int>()
        val supersededClientIds = LinkedHashSet<String>()
        sessions.forEach { session ->
            val refTs = session.deltas.lastOrNull()?.timestampMs
                ?: (session.endTimeMs - SINGLE_POINT_MIN_SPAN_MS).coerceAtLeast(session.startTimeMs)
            val localDate = Instant.ofEpochMilli(refTs).atZone(zoneId).toLocalDate()
            val yyyymmdd = toYyyyMmDd(localDate)
            coveredDates += yyyymmdd
            val date0600Ms = localDate.atTime(6, 0).atZone(zoneId).toInstant().toEpochMilli()
            if (sessions.none { it.startTimeMs == date0600Ms }) {
                supersededClientIds += "ohealthconnect-skintemp-$date0600Ms"
            }
        }

        val minStatYyyyMmDd = minStatDate?.let(::toYyyyMmDd)
        dailyStats
            .sortedWith(compareBy<WristTempDailyStat> { it.dateYyyyMmDd }.thenByDescending { it.confidence })
            .forEach { stat ->
                if (stat.confidence <= 0 ||
                    stat.valueCentiC !in VALID_TEMP_CENTI_C_RANGE ||
                    stat.baselineCentiC !in VALID_TEMP_CENTI_C_RANGE
                ) {
                    return@forEach
                }
                if (minStatYyyyMmDd != null && stat.dateYyyyMmDd < minStatYyyyMmDd) {
                    return@forEach
                }
                val date = parseYyyyMmDd(stat.dateYyyyMmDd) ?: return@forEach
                val startMs = date.atTime(6, 0).atZone(zoneId).toInstant().toEpochMilli()
                if (startMs > nowMs) return@forEach
                if (!coveredDates.add(stat.dateYyyyMmDd)) return@forEach
                val endMs = startMs + SINGLE_POINT_MIN_SPAN_MS
                val baselineC = round2(stat.baselineCentiC / 100.0)
                val deltaC = round2((stat.valueCentiC - stat.baselineCentiC) / 100.0)
                sessions += WristTempSession(
                    startTimeMs = startMs,
                    endTimeMs = endMs,
                    zoneOffsetSeconds = zoneOffsetProvider(startMs),
                    baselineCelsius = baselineC,
                    deltas = listOf(WristTempDelta(timestampMs = startMs, deltaCelsius = deltaC)),
                    deviceModel = stat.deviceModel?.trim()?.takeIf(String::isNotEmpty),
                )
            }

        return WristTempGroupedResult(
            sessions = sessions.sortedBy { it.startTimeMs },
            supersededStatClientIds = supersededClientIds.toList(),
        )
    }

    private fun toYyyyMmDd(date: LocalDate): Int =
        date.year * 10000 + date.monthValue * 100 + date.dayOfMonth

    private fun parseYyyyMmDd(dateYyyyMmDd: Int): LocalDate? {
        if (dateYyyyMmDd < 19700101) return null
        val year = dateYyyyMmDd / 10000
        val month = (dateYyyyMmDd / 100) % 100
        val day = dateYyyyMmDd % 100
        return runCatching { LocalDate.of(year, month, day) }.getOrNull()
    }

    private fun round2(v: Double): Double = round(v * 100.0) / 100.0
}
