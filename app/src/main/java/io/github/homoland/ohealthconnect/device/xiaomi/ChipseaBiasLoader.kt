package io.github.homoland.ohealthconnect.device.xiaomi

import android.content.Context
import chipsea.bias.v432.CSBiasAPI
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.EightElectrodeMetrics
import io.github.homoland.ohealthconnect.device.SegmentMetrics
import io.github.homoland.ohealthconnect.device.UserProfile
import java.io.File
import kotlin.math.roundToInt

/**
 * Dynamically loads on-device `libchipsea_bias_v432.so` from Mi Fitness (`com.mi.health`).
 * No closed-source native library is bundled with OHealth Connect.
 */
internal object ChipseaBiasLoader {
    @Volatile
    private var loaded = false

    @Synchronized
    fun ensureLoaded(context: Context, hintedPath: String?): Boolean {
        if (loaded) return true
        val pmPath = runCatching {
            context.packageManager.getApplicationInfo("com.mi.health", 0)
                .nativeLibraryDir
                ?.let { "$it/libchipsea_bias_v432.so" }
        }.getOrNull()
        val candidates = listOfNotNull(
            hintedPath?.takeIf { it.isNotBlank() },
            pmPath?.takeIf { it.isNotBlank() },
        ).distinct()
        if (candidates.isEmpty()) return false
        for (path in candidates) {
            val file = File(path)
            if (!file.isFile) continue
            try {
                System.load(file.absolutePath)
                loaded = true
                BridgeLog.i("MS3001 dynamically loaded on-device Chipsea bias library")
                return true
            } catch (err: Throwable) {
                BridgeLog.e("MS3001 failed to load on-device Chipsea bias library", err)
            }
        }
        BridgeLog.i("MS3001 Chipsea bias library not found on device")
        return false
    }

    fun calculate(
        context: Context,
        hintedPath: String?,
        profile: UserProfile,
        weightKg: Double,
        impedances12: IntArray,
    ): EightElectrodeMetrics? {
        if (profile.age < 18) {
            BridgeLog.i("MS3001 Chipsea bias skipped: profile age < 18")
            return null
        }
        if (profile.heightCm !in 90.0..220.0) {
            BridgeLog.i("MS3001 Chipsea bias skipped: profile height out of range")
            return null
        }
        if (weightKg !in 20.0..150.0) {
            BridgeLog.i("MS3001 Chipsea bias skipped: weight out of range")
            return null
        }
        if (impedances12.size != 12 || impedances12.any { it <= 0 }) {
            BridgeLog.i("MS3001 Chipsea bias skipped: invalid impedance channels")
            return null
        }
        if (!ensureLoaded(context, hintedPath)) {
            BridgeLog.i("MS3001 Chipsea bias skipped: native library unavailable")
            return null
        }

        val info = CSBiasAPI.CSBiasPersonalInfoV432().apply {
            sex = if (profile.male) 1 else 0
            age = profile.age
            height = (profile.heightCm * 10.0).roundToInt()
            weight = (weightKg * 10.0).roundToInt()
            current_measuring_impedance = impedances12
        }
        val resp = runCatching { CSBiasAPI.cs_bias_v432(info) }
            .onFailure { BridgeLog.e("MS3001 Chipsea bias calculation threw", it) }
            .getOrNull()
            ?: return null
        val d = resp.data ?: run {
            BridgeLog.i("MS3001 Chipsea bias returned null data")
            return null
        }
        if (d.out_bfp <= 0f) {
            BridgeLog.i("MS3001 Chipsea bias returned non-positive bodyfat")
            return null
        }

        val slm = pos(d.out_slm)
        val bmc = pos(d.out_bmc)
        val pm = pos(d.out_pm)
        val bfm = pos(d.out_bfm)

        return EightElectrodeMetrics(
            bmi = pos(d.out_bmi),
            bodyFatPercent = pos(d.out_bfp),
            fatMassKg = bfm,
            muscleMassKg = slm,
            muscleRate = slm?.let { round1((it / weightKg) * 100.0) },
            smi = pos(d.out_limbmi),
            waterPercent = pos(d.out_bwp),
            waterMassKg = pos(d.out_bwm),
            proteinPercent = pm?.let { round1((it / weightKg) * 100.0) },
            boneMassKg = bmc,
            boneRate = bmc?.let { round2((it / weightKg) * 100.0) },
            visceralFat = d.out_vfr.takeIf { it > 0 }?.toDouble(),
            bmr = d.out_bmr.takeIf { it > 0 },
            metabolicAge = d.out_ma.takeIf { it > 0 },
            bodyScore = d.out_sbc.takeIf { it > 0 }?.toDouble(),
            waistHipRatio = pos(d.out_whr)?.let { round2(it) },
            fatFreeMassKg = bfm?.let { round2(weightKg - it) }?.takeIf { it > 0.0 },
            bodyType = d.out_bt.takeIf { it > 0 },
            leftArm = seg(d.out_lam, d.out_lam_s, d.out_lam_p, d.out_lafm, d.out_lafm_s, d.out_lafm_p),
            rightArm = seg(d.out_ram, d.out_ram_s, d.out_ram_p, d.out_rafm, d.out_rafm_s, d.out_rafm_p),
            trunk = seg(d.out_tm, d.out_tm_s, d.out_tm_p, d.out_tfm, d.out_tfm_s, d.out_tfm_p),
            leftLeg = seg(d.out_llm, d.out_llm_s, d.out_llm_p, d.out_llfm, d.out_llfm_s, d.out_llfm_p),
            rightLeg = seg(d.out_rlm, d.out_rlm_s, d.out_rlm_p, d.out_rlfm, d.out_rlfm_s, d.out_rlfm_p),
        )
    }

    private fun seg(m: Float, ms: Int, mp: Float, f: Float, fs: Int, fp: Float): SegmentMetrics {
        val muscleMass = pos(m)
        val fatMass = pos(f)
        val muscleRate = muscleMass?.let {
            if (ms in -1..1) SegmentLevelMapper.muscleRateFromLevel(ms)
            else SegmentLevelMapper.normalizeStandardRate(mp.toDouble())
        }
        val fatRate = fatMass?.let {
            if (fs in -1..1) SegmentLevelMapper.fatRateFromLevel(fs)
            else SegmentLevelMapper.normalizeStandardRate(fp.toDouble())
        }
        return SegmentMetrics(
            muscleMassKg = muscleMass,
            muscleRate = muscleRate,
            fatMassKg = fatMass,
            fatRate = fatRate,
        )
    }

    private fun pos(value: Float): Double? =
        value.toDouble().takeIf { it.isFinite() && it > 0.0 }

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0
}
