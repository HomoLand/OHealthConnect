package io.github.homoland.ohealthscalebridge.device.xiaomi

/**
 * Maps Xiaomi / Chipsea segmental level codes (-1 low, 0 normal, +1 high/excellent)
 * to standard-ratio percentages expected by OPPO Health's body composition rules
 * (metric 23 muscle: <80 low, 80..115/120 normal, >=120 excellent;
 * metric 24 fat: <80 low, 80..160 normal, >=160 high).
 */
internal object SegmentLevelMapper {
    fun muscleRateFromLevel(level: Int): Double = when {
        level < 0 -> 70.0
        level > 0 -> 125.0
        else -> 100.0
    }

    fun fatRateFromLevel(level: Int): Double = when {
        level < 0 -> 70.0
        level > 0 -> 170.0
        else -> 100.0
    }

    /**
     * Rejects zero or raw whole-body weight share values (<40%) so Chipsea/Mi Cloud
     * level enums are used cleanly for OPPO Health's standard-ratio rules.
     */
    fun normalizeStandardRate(raw: Double?): Double? =
        raw?.takeIf { it.isFinite() && it >= 40.0 }

    fun parseTextOrIntLevel(raw: Any?): Int? {
        if (raw == null) return null
        if (raw is Number) {
            val v = raw.toInt()
            return if (v in -1..1) v else null
        }
        val text = raw.toString().trim()
        if (text.isEmpty()) return null
        text.toIntOrNull()?.let { v ->
            if (v in -1..1) return v
        }
        return when (text.uppercase(java.util.Locale.ROOT)) {
            "LOW", "偏低", "不足", "BELOW" -> -1
            "NORMAL", "STANDARD", "标准", "正常" -> 0
            "HIGH", "EXCELLENT", "偏高", "高", "优秀", "充足", "ABOVE" -> 1
            else -> null
        }
    }
}
