package io.github.homoland.ohealthconnect.device

import android.content.Context

data class BridgeDevice(
    val mac: String,
    val name: String,
    val model: String,
)

data class UserProfile(
    val age: Int,
    val male: Boolean,
    val targetKg: Double,
    val userSlot: Int = 1,
    val heightCm: Double = 170.0,
)

data class SegmentMetrics(
    val muscleMassKg: Double? = null,
    val muscleRate: Double? = null,
    val fatMassKg: Double? = null,
    val fatRate: Double? = null,
) {
    fun hasAny(): Boolean = muscleMassKg != null || muscleRate != null || fatMassKg != null || fatRate != null
}

data class EightElectrodeMetrics(
    val bmi: Double? = null,
    val bodyFatPercent: Double? = null,
    val fatMassKg: Double? = null,
    val muscleMassKg: Double? = null,
    val muscleRate: Double? = null,
    val skeletalMuscleMassKg: Double? = null,
    val smi: Double? = null,
    val waterPercent: Double? = null,
    val waterMassKg: Double? = null,
    val proteinPercent: Double? = null,
    val boneMassKg: Double? = null,
    val boneRate: Double? = null,
    val visceralFat: Double? = null,
    val bmr: Int? = null,
    val metabolicAge: Int? = null,
    val bodyScore: Double? = null,
    val waistHipRatio: Double? = null,
    val fatFreeMassKg: Double? = null,
    val bodyType: Int? = null,
    val leftArm: SegmentMetrics = SegmentMetrics(),
    val rightArm: SegmentMetrics = SegmentMetrics(),
    val trunk: SegmentMetrics = SegmentMetrics(),
    val leftLeg: SegmentMetrics = SegmentMetrics(),
    val rightLeg: SegmentMetrics = SegmentMetrics(),
)

data class EightElectrodeImpedance(
    val body20k: Double,
    val handL20k: Double,
    val handR20k: Double,
    val footL20k: Double,
    val footR20k: Double,
    val body100k: Double,
    val handL100k: Double,
    val handR100k: Double,
    val footL100k: Double,
    val footR100k: Double,
)

data class MeasurementRecord(
    val timestampEpochSeconds: Long,
    val weightKg: Double,
    val resistanceOhm: Int?,
    val resistance250KhzOhm: Double? = null,
    val heartRateBpm: Int? = null,
    val eightElectrode: EightElectrodeMetrics? = null,
    val eightImpedance: EightElectrodeImpedance? = null,
)

interface DeviceDriver {
    val model: String
    fun hasSession(mac: String): Boolean = false
    fun isConnected(mac: String): Boolean = false
    fun prepareHandoffToMeasure(mac: String): Boolean = false
    fun hasPendingHandoff(mac: String): Boolean = false
    fun releasePendingHandoff(mac: String) {}

    fun scan(
        context: Context,
        timeoutMs: Long,
        onDevice: (BridgeDevice) -> Unit,
        onTimeout: () -> Unit,
        onError: (Throwable) -> Unit,
    ): () -> Unit

    fun verifyForBind(
        context: Context,
        mac: String,
        onSuccess: () -> Unit,
        onError: (Throwable) -> Unit,
    )

    fun measure(
        context: Context,
        mac: String,
        profile: UserProfile,
        onLiveWeight: (Double) -> Unit,
        onFinal: (MeasurementRecord) -> Unit,
        onHistory: (MeasurementRecord) -> Unit,
        onError: (Throwable) -> Unit,
    )

    fun disconnect(mac: String)
}

/** Drivers with a bounded, independently cancellable history transport. */
interface HistoryDeviceDriver : DeviceDriver {
    fun receiveHistory(
        context: Context,
        mac: String,
        profile: UserProfile,
        onHistory: (MeasurementRecord) -> Unit,
        onConnected: (Boolean) -> Unit,
        onError: (Throwable) -> Unit,
    )
}
