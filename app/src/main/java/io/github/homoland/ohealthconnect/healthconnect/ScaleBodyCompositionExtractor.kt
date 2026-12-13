package io.github.homoland.ohealthconnect.healthconnect

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

internal data class ExtractedScaleSample(
    val timestampMs: Long,
    val zoneOffsetSeconds: Int,
    val weightKg: Double,
    val bodyFatPct: Double?,
    val heartRateBpm: Int?,
    val leanBodyMassKg: Double?,
    val boneMassKg: Double?,
    val bodyWaterMassKg: Double?,
    val bmrKcalPerDay: Double?,
    val deviceModel: String?,
) {
    val hasCompanionMetrics: Boolean
        get() = leanBodyMassKg != null ||
            boneMassKg != null ||
            bodyWaterMassKg != null ||
            bmrKcalPerDay != null
}

internal object ScaleBodyCompositionExtractor {
    private const val CODE_BODY_FAT_PCT = 1
    private const val CODE_WATER_PCT = 11
    private const val CODE_WATER_KG = 12
    private const val CODE_BONE_PCT = 15
    private const val CODE_BONE_KG = 16
    private const val CODE_BMR = 18
    private const val CODE_LEAN_MASS_KG = 22

    fun parseWeightKg(raw: String?): Double? {
        val value = raw?.trim()?.toDoubleOrNull() ?: return null
        if (!value.isFinite() || value <= 0.0) return null
        val kg = if (value > 500.0) value / 1000.0 else value
        return kg.takeIf { it > 0.0 && it <= 500.0 }
    }

    fun parseBodyFatPct(rawHundredths: Int?, metrics: Map<Int, Double>): Double? {
        val fromInt = rawHundredths
            ?.takeIf { it in 100..9900 }
            ?.let { it / 100.0 }
        val pct = fromInt ?: metrics[CODE_BODY_FAT_PCT]
        return pct?.takeIf { it.isFinite() && it > 0.0 && it < 100.0 }
    }

    fun parseHeartRateBpm(raw: String?): Int? {
        val value = raw?.trim()?.toDoubleOrNull()?.toInt() ?: return null
        return value.takeIf { it in 30..240 }
    }

    fun parseMetrics(detailJson: String?): Map<Int, Double> {
        val raw = detailJson?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyMap()
        return runCatching {
            val arr = JSONObject(raw).optJSONArray("bodyComposition") ?: return@runCatching emptyMap()
            buildMap {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val code = obj.optInt("metricCode", -1)
                    val value = obj.optDouble("value", Double.NaN)
                    if (code >= 0 && value.isFinite()) {
                        put(code, value)
                    }
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun extract(
        measurementTimeMs: Long,
        weightRaw: String?,
        bodyFatRateHundredths: Int?,
        heartRateRaw: String?,
        bodyCompositionDetailJson: String?,
        deviceModel: String?,
        zoneOffsetSeconds: Int = ZoneId.systemDefault().rules.getOffset(Instant.ofEpochMilli(measurementTimeMs)).totalSeconds,
    ): ExtractedScaleSample? {
        if (measurementTimeMs <= 0L) return null
        val weightKg = parseWeightKg(weightRaw) ?: return null
        val metrics = parseMetrics(bodyCompositionDetailJson)
        val bodyFatPct = parseBodyFatPct(bodyFatRateHundredths, metrics)
        val heartRate = parseHeartRateBpm(heartRateRaw)

        val leanFromJson = metrics[CODE_LEAN_MASS_KG]?.takeIf { it > 0.0 && it <= weightKg }
        val leanFallback = bodyFatPct?.let { pct ->
            (weightKg * (1.0 - pct / 100.0)).takeIf { it > 0.0 && it <= weightKg }
        }
        val leanBodyMassKg = leanFromJson ?: leanFallback

        val boneFromJson = metrics[CODE_BONE_KG]?.takeIf { it > 0.0 && it <= 20.0 }
        val boneFallback = metrics[CODE_BONE_PCT]
            ?.takeIf { it > 0.0 && it <= 30.0 }
            ?.let { pct -> (weightKg * pct / 100.0).takeIf { it > 0.0 && it <= 20.0 } }
        val boneMassKg = boneFromJson ?: boneFallback

        val waterFromJson = metrics[CODE_WATER_KG]?.takeIf { it > 0.0 && it <= weightKg }
        val waterFallback = metrics[CODE_WATER_PCT]
            ?.takeIf { it > 0.0 && it < 100.0 }
            ?.let { pct -> (weightKg * pct / 100.0).takeIf { it > 0.0 && it <= weightKg } }
        val bodyWaterMassKg = waterFromJson ?: waterFallback

        val bmr = metrics[CODE_BMR]?.takeIf { it in 200.0..10000.0 }

        return ExtractedScaleSample(
            timestampMs = measurementTimeMs,
            zoneOffsetSeconds = zoneOffsetSeconds,
            weightKg = round2(weightKg),
            bodyFatPct = bodyFatPct?.let(::round2),
            heartRateBpm = heartRate,
            leanBodyMassKg = leanBodyMassKg?.let(::round2),
            boneMassKg = boneMassKg?.let(::round2),
            bodyWaterMassKg = bodyWaterMassKg?.let(::round2),
            bmrKcalPerDay = bmr?.let(::round2),
            deviceModel = deviceModel?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    fun kcalPerDayToWatts(kcalPerDay: Double): Double = kcalPerDay * 4184.0 / 86400.0

    fun isNearEqual(a: Double, b: Double, eps: Double = 1e-4): Boolean = abs(a - b) <= eps

    private fun round2(v: Double): Double = kotlin.math.round(v * 100.0) / 100.0
}
