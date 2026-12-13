package io.github.homoland.ohealthconnect.healthconnect

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WristTempSessionGrouperTest {
    @Test
    fun groupsNightlyPointsAndSplitsAcrossLongGapOrChangedBaseline() {
        val base = 1_765_000_000_000L
        val points = listOf(
            WristTempPoint(base + 60_000L, 3625, 3600, "OPPO Watch"),
            WristTempPoint(base, 3610, 3600, "OPPO Watch"),
            // Invalid out-of-range reading filtered out
            WristTempPoint(base + 120_000L, 0, 3600, "OPPO Watch"),
            // Gap > 2 hours starts second session
            WristTempPoint(base + 3 * 60 * 60 * 1000L, 3650, 3610, "OPPO Watch"),
        )

        val sessions = WristTempSessionGrouper.group(points) { 28800 }
        assertEquals(2, sessions.size)

        val first = sessions[0]
        assertEquals(base, first.startTimeMs)
        assertEquals(base + 120_000L, first.endTimeMs)
        assertTrue(first.deltas.last().timestampMs < first.endTimeMs)
        assertEquals(36.0, first.baselineCelsius, 1e-4)
        assertEquals(2, first.deltas.size)
        assertEquals(0.10, first.deltas[0].deltaCelsius, 1e-4)
        assertEquals(0.25, first.deltas[1].deltaCelsius, 1e-4)

        val second = sessions[1]
        assertTrue(second.endTimeMs > second.startTimeMs)
        assertTrue(second.deltas.last().timestampMs < second.endTimeMs)
        assertEquals(36.1, second.baselineCelsius, 1e-4)
        assertEquals(1, second.deltas.size)
        assertEquals(0.40, second.deltas[0].deltaCelsius, 1e-4)
    }

    @Test
    fun groupWithStatsResolvesMissingPointBaselinesAndSynthesizesStatOnlyDays() {
        val zone = ZoneId.of("Asia/Shanghai")
        // Sleep starts on 2026-12-08 23:30 and ends on 2026-12-09 00:30 with point baselines = 0
        val dec8Late = LocalDate.of(2026, 12, 8).atTime(23, 30).atZone(zone).toInstant().toEpochMilli()
        val dec9Early = LocalDate.of(2026, 12, 9).atTime(0, 30).atZone(zone).toInstant().toEpochMilli()
        val points = listOf(
            WristTempPoint(dec8Late, 3620, 0, "OPPO Watch"),
            WristTempPoint(dec9Early, 3630, 0, "OPPO Watch"),
        )
        val dailyStats = listOf(
            // Belongs to the wake-up date 2026-12-09 (already covered by 1063 points -> must NOT duplicate)
            WristTempDailyStat(20261209, 3625, 3600, confidence = 1, deviceModel = "OPPO Watch"),
            // Stat-only day 2026-12-10 -> must synthesize a daily session
            WristTempDailyStat(20261210, 3642, 3610, confidence = 1, deviceModel = "OPPO Watch"),
            // Low confidence / invalid day -> ignored
            WristTempDailyStat(20261211, 3640, 3610, confidence = 0, deviceModel = "OPPO Watch"),
        )

        val sessions = WristTempSessionGrouper.groupWithStats(
            points = points,
            dailyStats = dailyStats,
            zoneId = zone,
            zoneOffsetProvider = { ts -> zone.rules.getOffset(Instant.ofEpochMilli(ts)).totalSeconds },
        )
        assertEquals(2, sessions.size)

        val nightSession = sessions[0]
        assertEquals(dec8Late, nightSession.startTimeMs)
        assertEquals(dec9Early + 60_000L, nightSession.endTimeMs)
        assertEquals(36.0, nightSession.baselineCelsius, 1e-4)
        assertEquals(2, nightSession.deltas.size)
        assertEquals(0.20, nightSession.deltas[0].deltaCelsius, 1e-4)
        assertEquals(0.30, nightSession.deltas[1].deltaCelsius, 1e-4)

        val statSession = sessions[1]
        val expectedStatStart = LocalDate.of(2026, 12, 10).atTime(6, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals(expectedStatStart, statSession.startTimeMs)
        assertEquals(expectedStatStart + 60_000L, statSession.endTimeMs)
        assertEquals(ZoneOffset.ofHours(8).totalSeconds, statSession.zoneOffsetSeconds)
        assertEquals(36.1, statSession.baselineCelsius, 1e-4)
        assertEquals(1, statSession.deltas.size)
        assertEquals(0.32, statSession.deltas[0].deltaCelsius, 1e-4)
    }

    @Test
    fun consecutiveNightStatsResolveWakeDateBaselineWithoutSuppressingSleepStartDayStat() {
        val zone = ZoneId.of("Asia/Shanghai")
        val dec8Late = LocalDate.of(2026, 12, 8).atTime(23, 30).atZone(zone).toInstant().toEpochMilli()
        val dec9Early = LocalDate.of(2026, 12, 9).atTime(0, 30).atZone(zone).toInstant().toEpochMilli()
        val points = listOf(
            WristTempPoint(dec8Late, 3620, 0, "OPPO Watch"),
            WristTempPoint(dec9Early, 3630, 0, "OPPO Watch"),
        )
        val dailyStats = listOf(
            WristTempDailyStat(20261208, 3605, 3590, confidence = 1, deviceModel = "OPPO Watch"),
            WristTempDailyStat(20261209, 3625, 3600, confidence = 1, deviceModel = "OPPO Watch"),
        )

        val sessions = WristTempSessionGrouper.groupWithStats(
            points = points,
            dailyStats = dailyStats,
            zoneId = zone,
            zoneOffsetProvider = { ts -> zone.rules.getOffset(Instant.ofEpochMilli(ts)).totalSeconds },
        )
        assertEquals(2, sessions.size)

        val dec8StatSession = sessions[0]
        val expectedDec8Start = LocalDate.of(2026, 12, 8).atTime(6, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals(expectedDec8Start, dec8StatSession.startTimeMs)
        assertEquals(35.9, dec8StatSession.baselineCelsius, 1e-4)
        assertEquals(0.15, dec8StatSession.deltas[0].deltaCelsius, 1e-4)

        val nightSession = sessions[1]
        assertEquals(dec8Late, nightSession.startTimeMs)
        assertEquals(dec9Early + 60_000L, nightSession.endTimeMs)
        assertEquals(36.0, nightSession.baselineCelsius, 1e-4)
        assertEquals(0.20, nightSession.deltas[0].deltaCelsius, 1e-4)
        assertEquals(0.30, nightSession.deltas[1].deltaCelsius, 1e-4)
    }

    @Test
    fun groupWithStats_gapFirstClusteringAcrossMidnight_2359CoveredDate_andSkipsFutureStats() {
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val day1Late = java.time.ZonedDateTime.of(2026, 6, 10, 23, 59, 0, 0, zone).toInstant().toEpochMilli()
        val day2Morning = java.time.ZonedDateTime.of(2026, 6, 11, 5, 30, 0, 0, zone).toInstant().toEpochMilli()
        val now = java.time.ZonedDateTime.of(2026, 6, 11, 12, 0, 0, 0, zone).toInstant().toEpochMilli()

        val sessions = WristTempSessionGrouper.groupWithStats(
            points = listOf(
                WristTempPoint(day1Late, 3420, -1, "OPPO Watch X2"),
                WristTempPoint(day2Morning, 3430, 3400, "OPPO Watch X2"),
            ),
            dailyStats = listOf(
                WristTempDailyStat(20260610, 3420, 3410, 90, "OPPO Watch X2"),
                WristTempDailyStat(20260612, 3430, 3410, 90, "OPPO Watch X2"),
            ),
            zoneId = zone,
            nowMs = now,
        )
        assertEquals(2, sessions.size)
        assertEquals(34.10, sessions[0].baselineCelsius, 0.001)
        assertEquals(34.00, sessions[1].baselineCelsius, 0.001)
    }
}
