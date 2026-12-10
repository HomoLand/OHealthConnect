package io.github.homoland.ohealthconnect.healthconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthConnectSyncPolicyTest {
    private val oneHourMs = 60L * 60 * 1000L
    private val oneDayMs = 24L * oneHourMs
    private val now = 1_770_000_000_000L

    @Test
    fun firstRunUsesThirtyDayLookback() {
        val start = HealthConnectSyncPolicy.computeWindowStart(
            storedWatermarkMs = 0L,
            nowMs = now,
            overlapMs = HealthConnectSyncPolicy.DELAYED_METRIC_OVERLAP_MS,
        )
        assertEquals(now - HealthConnectSyncPolicy.INITIAL_LOOKBACK_MS, start)
    }

    @Test
    fun emptySyncDoesNotAdvanceWatermark() {
        val prev = now - 6 * oneHourMs
        val next = HealthConnectSyncPolicy.nextWatermark(
            storedWatermarkMs = prev,
            maxObservedRecordTsMs = null,
            nowMs = now,
        )
        assertEquals(prev, next)

        val zeroNext = HealthConnectSyncPolicy.nextWatermark(
            storedWatermarkMs = prev,
            maxObservedRecordTsMs = 0L,
            nowMs = now,
        )
        assertEquals(prev, zeroNext)
    }

    @Test
    fun delayedOvernightSleepHrvFallsInside48hOverlapWindow() {
        // Watch synced a single afternoon reading at T-1h and advanced watermark to T-1h,
        // while overnight sleep HRV readings from T-18h..T-10h arrived later.
        val prevWatermark = now - oneHourMs
        val start = HealthConnectSyncPolicy.computeWindowStart(
            storedWatermarkMs = prevWatermark,
            nowMs = now,
            overlapMs = HealthConnectSyncPolicy.DELAYED_METRIC_OVERLAP_MS,
        )
        val overnightSleepStart = now - 18 * oneHourMs
        assertTrue(start <= overnightSleepStart)
        assertEquals(prevWatermark - 2 * oneDayMs, start)
    }

    @Test
    fun highFreqOverlapRewinds24hAndClampsTo30DayFloor() {
        val recentStart = HealthConnectSyncPolicy.computeWindowStart(
            storedWatermarkMs = now - 2 * oneHourMs,
            nowMs = now,
            overlapMs = HealthConnectSyncPolicy.HIGH_FREQ_METRIC_OVERLAP_MS,
        )
        assertEquals(now - 2 * oneHourMs - oneDayMs, recentStart)

        val nearFloorWatermark = now - HealthConnectSyncPolicy.INITIAL_LOOKBACK_MS + oneHourMs
        val clampedStart = HealthConnectSyncPolicy.computeWindowStart(
            storedWatermarkMs = nearFloorWatermark,
            nowMs = now,
            overlapMs = HealthConnectSyncPolicy.DELAYED_METRIC_OVERLAP_MS,
        )
        assertEquals(now - HealthConnectSyncPolicy.INITIAL_LOOKBACK_MS, clampedStart)
    }

    @Test
    fun fullBackfillIgnoresExistingWatermark() {
        val start = HealthConnectSyncPolicy.computeWindowStart(
            storedWatermarkMs = now - oneHourMs,
            nowMs = now,
            overlapMs = HealthConnectSyncPolicy.DELAYED_METRIC_OVERLAP_MS,
            fullBackfill = true,
        )
        assertEquals(now - HealthConnectSyncPolicy.INITIAL_LOOKBACK_MS, start)
    }

    @Test
    fun nextWatermarkCapsAtNowAndNeverRegresses() {
        val prev = now - 2 * oneHourMs
        val newer = HealthConnectSyncPolicy.nextWatermark(
            storedWatermarkMs = prev,
            maxObservedRecordTsMs = now - 30 * 60_000L,
            nowMs = now,
        )
        assertEquals(now - 30 * 60_000L, newer)

        val clampedToNow = HealthConnectSyncPolicy.nextWatermark(
            storedWatermarkMs = prev,
            maxObservedRecordTsMs = now + 60_000L,
            nowMs = now,
        )
        assertEquals(now, clampedToNow)

        val keptPrev = HealthConnectSyncPolicy.nextWatermark(
            storedWatermarkMs = prev,
            maxObservedRecordTsMs = now - 10 * oneHourMs,
            nowMs = now,
        )
        assertEquals(prev, keptPrev)
    }

    @Test
    fun watermarkJsonRoundTripAndMalformedTolerance() {
        val encoded = HealthConnectSyncPolicy.encodeWatermarks(
            mapOf(
                "acc_hrv" to 1_770_000_001_000L,
                "acc_temp" to 1_769_999_000_000L,
                "" to 123L,
                "acc_zero" to 0L,
            ),
        )
        val parsed = HealthConnectSyncPolicy.parseWatermarks(encoded)
        assertEquals(2, parsed.size)
        assertEquals(1_770_000_001_000L, parsed["acc_hrv"])
        assertEquals(1_769_999_000_000L, parsed["acc_temp"])

        assertTrue(HealthConnectSyncPolicy.parseWatermarks("{bad json").isEmpty())
        assertTrue(HealthConnectSyncPolicy.parseWatermarks(null).isEmpty())
    }
}
