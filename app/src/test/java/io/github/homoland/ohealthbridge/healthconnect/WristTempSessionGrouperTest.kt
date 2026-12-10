package io.github.homoland.ohealthbridge.healthconnect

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
        assertEquals(base + 60_000L, first.endTimeMs)
        assertEquals(36.0, first.baselineCelsius, 1e-4)
        assertEquals(2, first.deltas.size)
        assertEquals(0.10, first.deltas[0].deltaCelsius, 1e-4)
        assertEquals(0.25, first.deltas[1].deltaCelsius, 1e-4)

        val second = sessions[1]
        assertTrue(second.endTimeMs > second.startTimeMs)
        assertEquals(36.1, second.baselineCelsius, 1e-4)
        assertEquals(1, second.deltas.size)
        assertEquals(0.40, second.deltas[0].deltaCelsius, 1e-4)
    }
}
