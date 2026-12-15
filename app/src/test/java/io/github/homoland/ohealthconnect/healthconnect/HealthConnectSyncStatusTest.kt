package io.github.homoland.ohealthconnect.healthconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthConnectSyncStatusTest {
    @Test
    fun connectingFormatUsesDefaultConnectingPrompt() {
        val snapshot = SyncProgressSnapshot.connecting(fullBackfill = true)
        assertTrue(snapshot.isRunning)
        assertFalse(snapshot.isError)
        assertEquals("正在连接 OPPO 健康...", HealthConnectSyncStatus.formatBannerText(snapshot))
    }

    @Test
    fun runningStepFormatIncludesStageLabelAndStepCounter() {
        val snapshot = SyncProgressSnapshot(
            state = HealthConnectSyncStatus.STATE_RUNNING,
            step = 3,
            totalSteps = 8,
            stageLabel = "血氧",
        )
        assertEquals("正在同步 血氧（3/8）...", HealthConnectSyncStatus.formatBannerText(snapshot))
    }

    @Test
    fun doneWithMixedCountsFormatsOrderedBreakdown() {
        val snapshot = SyncProgressSnapshot(
            state = HealthConnectSyncStatus.STATE_DONE,
            hostWritten = 16,
            companionWritten = 5,
            hrvCount = 4,
            scaleHostCount = 2,
            spo2Count = 0,
            hrCount = 5,
            sleepCount = 1,
            dailyActivityCount = 3,
            distanceCount = 1,
            scaleCompanionCount = 3,
            skinTempCount = 2,
            activeCalCount = 7,
            cleanedCount = 4,
        )
        assertEquals(21, snapshot.totalWritten)
        assertFalse(snapshot.isError)
        assertEquals(
            "同步完成：已写入 21 条（HRV 4、体脂秤 2、心率 5、睡眠 1、步数与热量 3、距离 1、体成分 3、腕温 2、活动消耗 7、清理重叠 4）",
            HealthConnectSyncStatus.formatBannerText(snapshot),
        )
    }

    @Test
    fun doneWithZeroCountsDistinguishesIncrementalAndFullBackfill() {
        val incremental = SyncProgressSnapshot(
            state = HealthConnectSyncStatus.STATE_DONE,
            fullBackfill = false,
        )
        assertEquals("同步完成：暂无新增数据", HealthConnectSyncStatus.formatBannerText(incremental))

        val backfill = SyncProgressSnapshot(
            state = HealthConnectSyncStatus.STATE_DONE,
            fullBackfill = true,
            lookbackDays = 90,
        )
        assertEquals("同步完成：近 90 天暂无可写入数据", HealthConnectSyncStatus.formatBannerText(backfill))

        val cleanedOnly = SyncProgressSnapshot(
            state = HealthConnectSyncStatus.STATE_DONE,
            fullBackfill = true,
            cleanedCount = 6,
        )
        assertEquals("同步完成：已清理 6 条重叠数据", HealthConnectSyncStatus.formatBannerText(cleanedOnly))
    }

    @Test
    fun doneWithPartialFailuresMarksErrorAndFormatsCounts() {
        val snapshot = SyncProgressSnapshot(
            state = HealthConnectSyncStatus.STATE_DONE,
            hostWritten = 6,
            hrvCount = 6,
            failedStages = 1,
        )
        assertTrue(snapshot.isError)
        assertEquals(
            "同步完成（部分项失败）：已写入 6 条（HRV 6）",
            HealthConnectSyncStatus.formatBannerText(snapshot),
        )
    }

    @Test
    fun errorStateShowsProvidedMessageOrFallback() {
        val custom = SyncProgressSnapshot.error("未获取到 OPPO 健康登录状态，请先打开 OPPO 健康")
        assertTrue(custom.isError)
        assertFalse(custom.isRunning)
        assertEquals(
            "未获取到 OPPO 健康登录状态，请先打开 OPPO 健康",
            HealthConnectSyncStatus.formatBannerText(custom),
        )

        val fallback = SyncProgressSnapshot(state = HealthConnectSyncStatus.STATE_ERROR)
        assertEquals("同步失败，请稍后重试", HealthConnectSyncStatus.formatBannerText(fallback))
    }

    @Test
    fun launcherAliasStateAndNextStateToggleCleanly() {
        assertFalse(
            HealthConnectBridgeActivity.isLauncherAliasEnabled(
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            ),
        )
        assertFalse(
            HealthConnectBridgeActivity.isLauncherAliasEnabled(
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            ),
        )
        assertTrue(
            HealthConnectBridgeActivity.isLauncherAliasEnabled(
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            ),
        )
        assertEquals(
            android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            HealthConnectBridgeActivity.nextLauncherAliasState(currentlyVisible = false),
        )
        assertEquals(
            android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            HealthConnectBridgeActivity.nextLauncherAliasState(currentlyVisible = true),
        )
    }
}
