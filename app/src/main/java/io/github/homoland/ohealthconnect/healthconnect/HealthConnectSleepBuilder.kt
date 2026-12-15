package io.github.homoland.ohealthconnect.healthconnect

/**
 * Builds deduplicated Health Connect sleep sessions from OPPO Health `DBSleepTable` rows
 * without the official `HCSleepDataStore` 30-minute holdback + watermark-jump bug.
 */
internal object HealthConnectSleepBuilder {
    const val STAGE_TYPE_AWAKE = 1
    const val STAGE_TYPE_SLEEPING_LIGHT = 4
    const val STAGE_TYPE_SLEEPING_DEEP = 5
    const val STAGE_TYPE_SLEEPING_REM = 6

    private const val SESSION_GAP_MS = 30 * 60_000L // 30 minutes
    private const val DEFAULT_STAGE_MS = 60_000L
    private const val FUTURE_TOLERANCE_MS = 5 * 60_000L

    private const val STATE_SESSION_START = 1
    private const val STATE_SESSION_END = 6

    internal data class RawSleepRow(
        val deviceUniqueId: String,
        val sleepType: Int,
        val sleepState: Int,
        val startTimestampMs: Long,
        val endTimestampMs: Long,
        val display: Int,
    )

    internal data class BuiltSleepStage(
        val startMs: Long,
        val endMs: Long,
        val platformStageType: Int,
    )

    internal data class BuiltSleepSession(
        val clientRecordId: String,
        val version: Long,
        val startMs: Long,
        val endMs: Long,
        val stages: List<BuiltSleepStage>,
        val deviceUniqueId: String,
    )

    fun mapSleepStateToPlatformStage(sleepState: Int): Int? = when (sleepState) {
        0, 5 -> STAGE_TYPE_AWAKE
        2 -> STAGE_TYPE_SLEEPING_DEEP
        3 -> STAGE_TYPE_SLEEPING_REM
        4 -> STAGE_TYPE_SLEEPING_LIGHT
        else -> null
    }

    fun buildSessions(
        rows: List<RawSleepRow>,
        nowMs: Long,
    ): List<BuiltSleepSession> {
        val visible = rows.filter { it.display == 1 && it.startTimestampMs > 0L }
        if (visible.isEmpty()) return emptyList()

        val groups = visible.groupBy { "${it.deviceUniqueId}#${it.sleepType}" }
        val built = LinkedHashMap<String, BuiltSleepSession>()

        for ((_, groupRows) in groups) {
            val sorted = groupRows.sortedWith(
                compareBy<RawSleepRow> { it.startTimestampMs }.thenBy { it.sleepState },
            )
            val sessions = splitGroupIntoSessions(sorted)
            for (sessionRows in sessions) {
                val session = buildSingleSession(sessionRows, nowMs) ?: continue
                val existing = built[session.clientRecordId]
                if (existing == null ||
                    session.endMs > existing.endMs ||
                    (session.endMs == existing.endMs && session.stages.size > existing.stages.size)
                ) {
                    built[session.clientRecordId] = session
                }
            }
        }

        return built.values.sortedBy { it.startMs }
    }

    private fun splitGroupIntoSessions(sorted: List<RawSleepRow>): List<List<RawSleepRow>> {
        if (sorted.isEmpty()) return emptyList()
        val sessions = mutableListOf<List<RawSleepRow>>()
        var current = mutableListOf<RawSleepRow>()
        var prevEffEnd = 0L

        for (row in sorted) {
            val rowEffEnd = if (row.endTimestampMs > row.startTimestampMs) {
                row.endTimestampMs
            } else {
                row.startTimestampMs
            }
            val shouldSplit = current.isNotEmpty() && (
                row.sleepState == STATE_SESSION_START ||
                    (row.startTimestampMs - prevEffEnd > SESSION_GAP_MS)
                )
            if (shouldSplit) {
                sessions += current
                current = mutableListOf()
            }
            current += row
            prevEffEnd = maxOf(prevEffEnd, rowEffEnd)
            if (row.sleepState == STATE_SESSION_END) {
                sessions += current
                current = mutableListOf()
                prevEffEnd = 0L
            }
        }
        if (current.isNotEmpty()) {
            sessions += current
        }
        return sessions
    }

    private fun buildSingleSession(
        rows: List<RawSleepRow>,
        nowMs: Long,
    ): BuiltSleepSession? {
        if (rows.isEmpty()) return null
        val sessionStart = rows.minOf { it.startTimestampMs }
        var sessionEnd = sessionStart

        for (i in rows.indices) {
            val row = rows[i]
            val nextStart = rows.getOrNull(i + 1)?.startTimestampMs
            val rowEffEnd = effectiveEndMs(row, nextStart)
            if (rowEffEnd > sessionEnd) {
                sessionEnd = rowEffEnd
            }
        }

        if (sessionEnd <= sessionStart) return null
        if (sessionEnd > nowMs + FUTURE_TOLERANCE_MS) return null
        sessionEnd = minOf(sessionEnd, nowMs)
        if (sessionEnd <= sessionStart) return null

        val stages = mutableListOf<BuiltSleepStage>()
        var lastStageEnd = sessionStart
        for (i in rows.indices) {
            val row = rows[i]
            val stageType = mapSleepStateToPlatformStage(row.sleepState) ?: continue
            val nextStart = rows.getOrNull(i + 1)?.startTimestampMs
            val rawEnd = effectiveEndMs(row, nextStart)
            val clampedStart = maxOf(row.startTimestampMs, sessionStart)
            val clampedEnd = minOf(rawEnd, sessionEnd)
            if (clampedEnd > clampedStart && clampedStart >= lastStageEnd) {
                stages += BuiltSleepStage(
                    startMs = clampedStart,
                    endMs = clampedEnd,
                    platformStageType = stageType,
                )
                lastStageEnd = clampedEnd
            }
        }

        // Ignore degenerate single boundary-only marker sessions that carry no sleep stage and < 1 min duration.
        if (stages.isEmpty() && sessionEnd - sessionStart < DEFAULT_STAGE_MS) {
            return null
        }

        val devId = rows.first().deviceUniqueId
        val devHex = Integer.toHexString(devId.hashCode())
        val clientRecordId = "sleep-$devHex-$sessionStart"
        return BuiltSleepSession(
            clientRecordId = clientRecordId,
            version = maxOf(sessionEnd, nowMs),
            startMs = sessionStart,
            endMs = sessionEnd,
            stages = stages,
            deviceUniqueId = devId,
        )
    }

    private fun effectiveEndMs(row: RawSleepRow, nextRowStartMs: Long?): Long = when {
        row.endTimestampMs > row.startTimestampMs -> row.endTimestampMs
        nextRowStartMs != null && nextRowStartMs > row.startTimestampMs ->
            minOf(nextRowStartMs, row.startTimestampMs + DEFAULT_STAGE_MS)
        row.sleepState == STATE_SESSION_START || row.sleepState == STATE_SESSION_END ->
            row.startTimestampMs
        else -> row.startTimestampMs + DEFAULT_STAGE_MS
    }
}
