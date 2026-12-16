package io.github.homoland.ohealthconnect.hook.oppo

import android.app.Activity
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
}
