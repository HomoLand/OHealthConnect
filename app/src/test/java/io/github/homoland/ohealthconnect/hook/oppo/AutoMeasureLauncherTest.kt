package io.github.homoland.ohealthconnect.hook.oppo

import android.app.Activity
import io.github.homoland.ohealthconnect.device.ftms.FtmsMachineType
import io.github.homoland.ohealthconnect.hook.ftms.FtmsSessionRuntime
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AutoMeasureLauncherTest {
    private class FakeBindActivity(
        var finishingState: Boolean = false,
        var destroyedState: Boolean = false,
    ) : Activity() {
        override fun isFinishing(): Boolean = finishingState
        override fun isDestroyed(): Boolean = destroyedState
    }

    private val cl = javaClass.classLoader!!
    private val bindClassName = OppoHostContract.BODY_FAT_SCALE_BIND_ACTIVITY

    @Before
    fun setUp() {
        AutoMeasureLauncher.resetBindStateForTesting()
    }

    @After
    fun tearDown() {
        AutoMeasureLauncher.resetBindStateForTesting()
        FtmsSessionRuntime.resetForTesting()
    }

    @Test
    fun staleDestroyedBindActivityDoesNotAbortSubsequentBindSearchDuringOnCreate() {
        val first = FakeBindActivity()
        AutoMeasureLauncher.onHostActivityCreated(first, bindClassName)
        AutoMeasureLauncher.onHostActivityResumed(first, cl, bindClassName)
        assertSame(first, AutoMeasureLauncher.activeBindActivity()?.get())

        first.finishingState = true
        AutoMeasureLauncher.onHostActivityPaused(first, bindClassName)
        first.destroyedState = true
        AutoMeasureLauncher.onHostActivityDestroyed(first, bindClassName)

        assertNull(AutoMeasureLauncher.activeBindActivity())
        assertFalse(AutoMeasureLauncher.isBindActivityDead())

        val second = FakeBindActivity()
        AutoMeasureLauncher.onHostActivityCreated(second, bindClassName)
        val capturedInOnCreate = AutoMeasureLauncher.activeBindActivity()?.get()
        assertSame(second, capturedInOnCreate)
        assertFalse(AutoMeasureLauncher.shouldAbortBindFlow(capturedInOnCreate))
        assertFalse(AutoMeasureLauncher.isBindActivityDead())
    }

    @Test
    fun oldDestroyDoesNotClearNewerBindActivityRef() {
        val first = FakeBindActivity()
        AutoMeasureLauncher.onHostActivityCreated(first, bindClassName)
        AutoMeasureLauncher.onHostActivityResumed(first, cl, bindClassName)

        // Pause without finishing (e.g., launching second bind activity before first destroys)
        AutoMeasureLauncher.onHostActivityPaused(first, bindClassName)
        assertSame(first, AutoMeasureLauncher.activeBindActivity()?.get())

        val second = FakeBindActivity()
        AutoMeasureLauncher.onHostActivityCreated(second, bindClassName)
        AutoMeasureLauncher.onHostActivityResumed(second, cl, bindClassName)

        first.finishingState = true
        first.destroyedState = true
        AutoMeasureLauncher.onHostActivityDestroyed(first, bindClassName)

        assertSame(second, AutoMeasureLauncher.activeBindActivity()?.get())
        assertFalse(AutoMeasureLauncher.shouldAbortBindFlow(second))
        assertTrue(AutoMeasureLauncher.shouldAbortBindFlow(first))
    }

    @Test
    fun skipsScaleKeepAliveDuringTreadmillScreensOrActiveFtmsSession() {
        val connClass = OppoHostContract.SPORT_DEVICE_CONNECTION_ACTIVITY
        val runClass = OppoHostContract.TREADMILL_RUNNING_ACTIVITY
        val guideClass = OppoHostContract.TREADMILL_GUIDE_ACTIVITY
        val deviceListClass = OppoHostContract.DEVICE_LIST_ACTIVITY
        val captureClass = OppoHostContract.CAPTURE_ACTIVITY
        val mainClass = "com.heytap.health.MainActivity"

        assertTrue(AutoMeasureLauncher.shouldSkipScaleKeepAlive(connClass, hasActiveFtmsSession = false))
        assertTrue(AutoMeasureLauncher.shouldSkipScaleKeepAlive(runClass, hasActiveFtmsSession = false))
        assertTrue(AutoMeasureLauncher.shouldSkipScaleKeepAlive(guideClass, hasActiveFtmsSession = false))
        assertTrue(AutoMeasureLauncher.shouldSkipScaleKeepAlive(deviceListClass, hasActiveFtmsSession = false))
        assertTrue(AutoMeasureLauncher.shouldSkipScaleKeepAlive(captureClass, hasActiveFtmsSession = false))
        assertTrue(AutoMeasureLauncher.shouldSkipScaleKeepAlive(mainClass, hasActiveFtmsSession = true))
        assertFalse(AutoMeasureLauncher.shouldSkipScaleKeepAlive(mainClass, hasActiveFtmsSession = false))

        assertFalse(AutoMeasureLauncher.isFtmsFlowActive())
        val connAct = FakeBindActivity()
        AutoMeasureLauncher.onHostActivityResumed(connAct, cl, connClass)
        assertTrue(AutoMeasureLauncher.isFtmsFlowActive())
        AutoMeasureLauncher.onHostActivityPaused(connAct, connClass)
        assertFalse(AutoMeasureLauncher.isFtmsFlowActive())

        val runAct = FakeBindActivity()
        AutoMeasureLauncher.onHostActivityResumed(runAct, cl, runClass)
        assertTrue(AutoMeasureLauncher.isFtmsFlowActive())
        runAct.destroyedState = true
        AutoMeasureLauncher.onHostActivityDestroyed(runAct, runClass)
        assertFalse(AutoMeasureLauncher.isFtmsFlowActive())

        val guideAct = FakeBindActivity()
        AutoMeasureLauncher.onHostActivityResumed(guideAct, cl, guideClass)
        assertTrue(AutoMeasureLauncher.isFtmsFlowActive())
        guideAct.destroyedState = true
        AutoMeasureLauncher.onHostActivityDestroyed(guideAct, guideClass)
        assertFalse(AutoMeasureLauncher.isFtmsFlowActive())
    }

    @Test
    fun outOfOrderPauseAndDestroyAcrossTreadmillActivitiesKeepFtmsFlowActive() {
        val connClass = OppoHostContract.SPORT_DEVICE_CONNECTION_ACTIVITY
        val runClass = OppoHostContract.TREADMILL_RUNNING_ACTIVITY
        val guideClass = OppoHostContract.TREADMILL_GUIDE_ACTIVITY

        // Out-of-order old.onPause() after new.onResume().
        val connAct = FakeBindActivity()
        val runAct = FakeBindActivity()
        AutoMeasureLauncher.onHostActivityResumed(connAct, cl, connClass)
        AutoMeasureLauncher.onHostActivityResumed(runAct, cl, runClass)
        AutoMeasureLauncher.onHostActivityPaused(connAct, connClass)
        assertTrue(AutoMeasureLauncher.isFtmsFlowActive())
        AutoMeasureLauncher.onHostActivityPaused(runAct, runClass)
        assertFalse(AutoMeasureLauncher.isFtmsFlowActive())

        // onDestroy() without matching onPause() after another activity resumed.
        val guideAct = FakeBindActivity()
        val nextRunAct = FakeBindActivity()
        AutoMeasureLauncher.onHostActivityResumed(guideAct, cl, guideClass)
        AutoMeasureLauncher.onHostActivityResumed(nextRunAct, cl, runClass)
        guideAct.destroyedState = true
        AutoMeasureLauncher.onHostActivityDestroyed(guideAct, guideClass)
        assertTrue(AutoMeasureLauncher.isFtmsFlowActive())
        nextRunAct.destroyedState = true
        AutoMeasureLauncher.onHostActivityDestroyed(nextRunAct, runClass)
        assertFalse(AutoMeasureLauncher.isFtmsFlowActive())
    }

    @Test
    fun liveFtmsSessionDrivesIsFtmsFlowActiveAndBlocksAutoLaunch() {
        assertFalse(AutoMeasureLauncher.isFtmsFlowActive())
        assertTrue(
            AutoMeasureLauncher.shouldAutoLaunch(
                hasForegroundActivity = true,
                measureOrBindVisible = false,
                hasActiveRuntimeSession = false,
                nowMs = 20_000L,
                lastAutoLaunchAtMs = 0L,
                lastMeasureClosedAtMs = 0L,
                ftmsFlowActive = false,
            ),
        )
        assertFalse(
            AutoMeasureLauncher.shouldAutoLaunch(
                hasForegroundActivity = true,
                measureOrBindVisible = false,
                hasActiveRuntimeSession = false,
                nowMs = 20_000L,
                lastAutoLaunchAtMs = 0L,
                lastMeasureClosedAtMs = 0L,
                ftmsFlowActive = true,
            ),
        )

        FtmsSessionRuntime.startSession("AA:BB:CC:DD:EE:01", FtmsMachineType.TREADMILL)
        assertTrue(AutoMeasureLauncher.isFtmsFlowActive())
        FtmsSessionRuntime.resetForTesting()
        assertFalse(AutoMeasureLauncher.isFtmsFlowActive())
    }
}
