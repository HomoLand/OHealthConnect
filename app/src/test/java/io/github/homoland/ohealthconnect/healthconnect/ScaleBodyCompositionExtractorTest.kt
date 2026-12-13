package io.github.homoland.ohealthconnect.healthconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScaleBodyCompositionExtractorTest {
    @Test
    fun extractsFullBodyCompositionFromGramsAndDetailJson() {
        val detail = """
            {
              "bodyComposition": [
                {"metricCode": 1, "value": 21.5},
                {"metricCode": 11, "value": 56.2},
                {"metricCode": 12, "value": 39.34},
                {"metricCode": 15, "value": 4.1},
                {"metricCode": 16, "value": 2.87},
                {"metricCode": 18, "value": 1620},
                {"metricCode": 22, "value": 54.95}
              ]
            }
        """.trimIndent()

        val sample = ScaleBodyCompositionExtractor.extract(
            measurementTimeMs = 1_765_000_000_000L,
            weightRaw = "70000",
            bodyFatRateHundredths = 2150,
            heartRateRaw = "72",
            bodyCompositionDetailJson = detail,
            deviceModel = "XIAOMI-MS3001",
            zoneOffsetSeconds = 28800,
        )

        assertNotNull(sample)
        val s = sample!!
        assertEquals(70.0, s.weightKg, 1e-4)
        assertEquals(21.5, s.bodyFatPct!!, 1e-4)
        assertEquals(72, s.heartRateBpm)
        assertEquals(54.95, s.leanBodyMassKg!!, 1e-4)
        assertEquals(2.87, s.boneMassKg!!, 1e-4)
        assertEquals(39.34, s.bodyWaterMassKg!!, 1e-4)
        assertEquals(1620.0, s.bmrKcalPerDay!!, 1e-4)
        assertEquals("XIAOMI-MS3001", s.deviceModel)
    }

    @Test
    fun fallsBackToPercentagesWhenMassCodesMissing() {
        val detail = """
            {
              "bodyComposition": [
                {"metricCode": 11, "value": 55.0},
                {"metricCode": 15, "value": 4.0}
              ]
            }
        """.trimIndent()

        val sample = ScaleBodyCompositionExtractor.extract(
            measurementTimeMs = 1_765_000_000_000L,
            weightRaw = "60.0",
            bodyFatRateHundredths = 2000,
            heartRateRaw = null,
            bodyCompositionDetailJson = detail,
            deviceModel = null,
            zoneOffsetSeconds = 28800,
        )!!

        assertEquals(60.0, sample.weightKg, 1e-4)
        assertEquals(20.0, sample.bodyFatPct!!, 1e-4)
        assertEquals(48.0, sample.leanBodyMassKg!!, 1e-4)
        assertEquals(2.4, sample.boneMassKg!!, 1e-4)
        assertEquals(33.0, sample.bodyWaterMassKg!!, 1e-4)
        assertNull(sample.heartRateBpm)
        assertNull(sample.bmrKcalPerDay)
    }

    @Test
    fun rejectsInvalidWeightOrTimestampAndConvertsBmrWatts() {
        assertNull(ScaleBodyCompositionExtractor.extract(0L, "70000", null, null, null, null, 0))
        assertNull(ScaleBodyCompositionExtractor.extract(1000L, "0", null, null, null, null, 0))
        assertNull(ScaleBodyCompositionExtractor.parseHeartRateBpm("999"))
        assertTrue(ScaleBodyCompositionExtractor.isNearEqual(83.68, ScaleBodyCompositionExtractor.kcalPerDayToWatts(1728.0), 1e-6))
        assertTrue(ScaleBodyCompositionExtractor.isNearEqual(80.7672, ScaleBodyCompositionExtractor.kcalPerDayToWatts(1667.85), 1e-4))
    }

    @Test
    fun hasCompanionMetrics_reflectsOptionalDetailFields() {
        val weightOnly = ScaleBodyCompositionExtractor.extract(1_765_000_000_000L, "68.5", null, null, null, "XIAOMI-S200", 0)!!
        assertFalse(weightOnly.hasCompanionMetrics)

        val withBone = weightOnly.copy(boneMassKg = 2.8)
        assertTrue(withBone.hasCompanionMetrics)
    }
}
