package io.github.homoland.ohealthconnect.healthconnect

internal object HealthConnectSyncStatus {
    const val ACTION_HC_SYNC_STATUS = "io.github.homoland.ohealthconnect.ACTION_HC_SYNC_STATUS"

    const val EXTRA_REQUEST_ID = "request_id"
    const val EXTRA_STATE = "state"
    const val EXTRA_STEP = "step"
    const val EXTRA_TOTAL_STEPS = "total_steps"
    const val EXTRA_STAGE_LABEL = "stage_label"
    const val EXTRA_FULL_BACKFILL = "full_backfill"
    const val EXTRA_LOOKBACK_DAYS = "lookback_days"

    const val EXTRA_HOST_WRITTEN = "host_written"
    const val EXTRA_COMPANION_WRITTEN = "companion_written"
    const val EXTRA_HRV_COUNT = "hrv_count"
    const val EXTRA_SCALE_HOST_COUNT = "scale_host_count"
    const val EXTRA_SPO2_COUNT = "spo2_count"
    const val EXTRA_HR_COUNT = "hr_count"
    const val EXTRA_SLEEP_COUNT = "sleep_count"
    const val EXTRA_DAILY_ACTIVITY_COUNT = "daily_activity_count"
    const val EXTRA_DISTANCE_COUNT = "distance_count"
    const val EXTRA_SCALE_COMPANION_COUNT = "scale_companion_count"
    const val EXTRA_SKIN_TEMP_COUNT = "skin_temp_count"
    const val EXTRA_ACTIVE_CAL_COUNT = "active_cal_count"
    const val EXTRA_CLEANED_COUNT = "cleaned_count"
    const val EXTRA_FAILED_STAGES = "failed_stages"
    const val EXTRA_ERROR_MESSAGE = "error_message"

    const val STATE_RUNNING = "running"
    const val STATE_DONE = "done"
    const val STATE_ERROR = "error"

    const val TOTAL_STEPS = 8

    fun formatBannerText(snapshot: SyncProgressSnapshot): String = when (snapshot.state) {
        STATE_RUNNING -> {
            if (snapshot.step <= 0) {
                snapshot.stageLabel.ifBlank { "正在连接 OPPO 健康..." }
            } else {
                "正在同步 ${snapshot.stageLabel}（${snapshot.step}/${snapshot.totalSteps}）..."
            }
        }
        STATE_ERROR -> snapshot.errorMessage?.takeIf { it.isNotBlank() } ?: "同步失败，请稍后重试"
        else -> {
            val parts = buildList {
                if (snapshot.hrvCount > 0) add("HRV ${snapshot.hrvCount}")
                if (snapshot.scaleHostCount > 0) add("体脂秤 ${snapshot.scaleHostCount}")
                if (snapshot.spo2Count > 0) add("血氧 ${snapshot.spo2Count}")
                if (snapshot.hrCount > 0) add("心率 ${snapshot.hrCount}")
                if (snapshot.sleepCount > 0) add("睡眠 ${snapshot.sleepCount}")
                if (snapshot.dailyActivityCount > 0) add("步数与热量 ${snapshot.dailyActivityCount}")
                if (snapshot.distanceCount > 0) add("距离 ${snapshot.distanceCount}")
                if (snapshot.scaleCompanionCount > 0 || snapshot.skinTempCount > 0 || snapshot.activeCalCount > 0) {
                    if (snapshot.scaleCompanionCount > 0) add("体成分 ${snapshot.scaleCompanionCount}")
                    if (snapshot.skinTempCount > 0) add("腕温 ${snapshot.skinTempCount}")
                    if (snapshot.activeCalCount > 0) add("活动消耗 ${snapshot.activeCalCount}")
                } else if (snapshot.companionWritten > 0) {
                    add("体成分与腕温 ${snapshot.companionWritten}")
                }
                if (snapshot.cleanedCount > 0) add("清理重叠 ${snapshot.cleanedCount}")
            }
            val breakdown = if (parts.isNotEmpty()) "（${parts.joinToString("、")}）" else ""
            when {
                snapshot.totalWritten == 0 && snapshot.cleanedCount == 0 && snapshot.failedStages == 0 -> {
                    if (snapshot.fullBackfill) {
                        "同步完成：近 ${snapshot.lookbackDays} 天暂无可写入数据"
                    } else {
                        "同步完成：暂无新增数据"
                    }
                }
                snapshot.totalWritten == 0 && snapshot.cleanedCount > 0 && snapshot.failedStages == 0 -> {
                    "同步完成：已清理 ${snapshot.cleanedCount} 条重叠数据"
                }
                snapshot.failedStages == 0 -> "同步完成：已写入 ${snapshot.totalWritten} 条$breakdown"
                else -> "同步完成（部分项失败）：已写入 ${snapshot.totalWritten} 条$breakdown"
            }
        }
    }
}

internal data class SyncProgressSnapshot(
    val state: String,
    val step: Int = 0,
    val totalSteps: Int = HealthConnectSyncStatus.TOTAL_STEPS,
    val stageLabel: String = "",
    val fullBackfill: Boolean = false,
    val lookbackDays: Int = HealthConnectSyncPolicy.DEFAULT_LOOKBACK_DAYS,
    val hostWritten: Int = 0,
    val companionWritten: Int = 0,
    val hrvCount: Int = 0,
    val scaleHostCount: Int = 0,
    val spo2Count: Int = 0,
    val hrCount: Int = 0,
    val sleepCount: Int = 0,
    val dailyActivityCount: Int = 0,
    val distanceCount: Int = 0,
    val scaleCompanionCount: Int = 0,
    val skinTempCount: Int = 0,
    val activeCalCount: Int = 0,
    val cleanedCount: Int = 0,
    val failedStages: Int = 0,
    val errorMessage: String? = null,
) {
    val isRunning: Boolean
        get() = state == HealthConnectSyncStatus.STATE_RUNNING

    val isError: Boolean
        get() = state == HealthConnectSyncStatus.STATE_ERROR || failedStages > 0

    val totalWritten: Int
        get() = hostWritten + companionWritten

    companion object {
        fun connecting(
            fullBackfill: Boolean,
            lookbackDays: Int = HealthConnectSyncPolicy.DEFAULT_LOOKBACK_DAYS,
        ): SyncProgressSnapshot = SyncProgressSnapshot(
            state = HealthConnectSyncStatus.STATE_RUNNING,
            step = 0,
            totalSteps = HealthConnectSyncStatus.TOTAL_STEPS,
            stageLabel = "正在连接 OPPO 健康...",
            fullBackfill = fullBackfill,
            lookbackDays = lookbackDays,
        )

        fun error(message: String): SyncProgressSnapshot = SyncProgressSnapshot(
            state = HealthConnectSyncStatus.STATE_ERROR,
            errorMessage = message,
        )
    }
}
