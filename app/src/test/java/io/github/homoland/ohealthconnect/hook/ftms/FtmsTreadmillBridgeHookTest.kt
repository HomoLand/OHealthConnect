package io.github.homoland.ohealthconnect.hook.ftms

import android.content.Intent
import io.github.homoland.ohealthconnect.hook.oppo.OppoReflect
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FtmsTreadmillBridgeHookTest {
    open class BaseExtData(bytes: ByteArray) {
        @JvmField
        val a: ByteArray = bytes

        fun b(format: Int, offset: Int): Int? {
            if (format != 18) return null
            if (offset + 2 > a.size) return null
            return (a[offset].toInt() and 0xFF) + ((a[offset + 1].toInt() and 0xFF) shl 8)
        }
    }

    /** Mirrors R8-stripped `pr.d extends xi.e` where neither `([B)` nor `()` constructor exists. */
    class StrippedExtData private constructor(@Suppress("UNUSED_PARAMETER") unused: Int) : BaseExtData(ByteArray(0))

    class DirectExtData(bytes: ByteArray) : BaseExtData(bytes)

    class RecordingIntent : Intent() {
        var addedFlags: Int = 0

        override fun addFlags(flags: Int): Intent {
            addedFlags = addedFlags or flags
            return this
        }
    }

    class LiveDataFixture {
        val removedObservers = mutableListOf<Any>()

        fun removeObserver(observer: Any) {
            removedObservers += observer
        }
    }

    class AlarmSchedulerFixture {
        var cancelCount = 0

        fun e() {
            cancelCount++
        }
    }

    class DialogFixture(private var showing: Boolean) {
        var dismissCount = 0

        fun isShowing(): Boolean = showing

        fun dismiss() {
            dismissCount++
            showing = false
        }
    }

    class LockScreenServiceFixture(@JvmField var p: Boolean)

    class ManagerFixture(
        @JvmField var i: Any? = null,
        val runDataLiveData: LiveDataFixture = LiveDataFixture(),
        val connectStateLiveData: LiveDataFixture = LiveDataFixture(),
        val runStatusLiveData: LiveDataFixture = LiveDataFixture(),
    ) {
        fun d(): LiveDataFixture = connectStateLiveData
        fun e(): LiveDataFixture = runDataLiveData
        fun f(): LiveDataFixture = runStatusLiveData
    }

    class ViewModelFixture(
        @JvmField var j: ManagerFixture,
        @JvmField var k: Any? = null,
    )

    class RunningActivityFixture(
        @JvmField var u: ViewModelFixture,
        @JvmField var E: Any? = null,
        @JvmField var F: String = "",
        @JvmField var I: String = "",
        @JvmField var C: Boolean = false,
        @JvmField var L: Boolean = false,
        @JvmField var Q: Any? = null,
        @JvmField var R: Any? = null,
        @JvmField var S: Any? = null,
        @JvmField var M: AlarmSchedulerFixture? = null,
        @JvmField var H: DialogFixture? = null,
    ) {
        var finishCount = 0

        fun finish() {
            finishCount++
        }
    }

    @Test
    fun createTreadmillExtData_fallsBackToAllocateInstanceAndFieldAWhenOneArgCtorIsStripped() {
        val payload = byteArrayOf(0x00, 0x00, 0x34, 0x12)

        val extData = FtmsTreadmillBridgeHook.createTreadmillExtData(StrippedExtData::class.java, payload)

        assertSame(StrippedExtData::class.java, extData.javaClass)
        assertArrayEquals(payload, OppoReflect.readField(extData, "a") as ByteArray)
        assertEquals(0x1234, OppoReflect.call(extData, "b", 18, 2))
    }

    @Test
    fun createTreadmillExtData_usesDirectOneArgConstructorWhenPresent() {
        val payload = byteArrayOf(0x00, 0x00, 0x78, 0x56)

        val extData = FtmsTreadmillBridgeHook.createTreadmillExtData(DirectExtData::class.java, payload)

        assertSame(DirectExtData::class.java, extData.javaClass)
        assertArrayEquals(payload, (extData as DirectExtData).a)
        assertEquals(0x5678, OppoReflect.call(extData, "b", 18, 2))
    }

    @Test
    fun treadmillNotificationReuseFlagsIncludeNewTaskReorderAndSingleTopWithoutClearTop() {
        val flags = FtmsTreadmillBridgeHook.TREADMILL_NOTIFICATION_REUSE_FLAGS
        assertTrue((flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        assertTrue((flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT) != 0)
        assertTrue((flags and Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0)
        assertEquals(0, flags and Intent.FLAG_ACTIVITY_CLEAR_TOP)

        val intent = RecordingIntent()
        val returned = FtmsTreadmillBridgeHook.applyTreadmillNotificationReuseFlags(intent)
        assertSame(intent, returned)
        assertEquals(flags, intent.addedFlags)
    }

    @Test
    fun shouldRedirectNotificationToTreadmill_gatesOnLockScreenServiceAndPhoneSport() {
        assertFalse(
            FtmsTreadmillBridgeHook.shouldRedirectNotificationToTreadmill(
                hasAliveRunningActivity = false,
                isLockScreenService = true,
                isTreadmillLockService = true,
                hasActiveFtmsSession = true,
                isPhoneSportActive = false,
            ),
        )
        // Non-LockScreenService context (e.g. BaseApplication from b0.c()) must never redirect.
        assertFalse(
            FtmsTreadmillBridgeHook.shouldRedirectNotificationToTreadmill(
                hasAliveRunningActivity = true,
                isLockScreenService = false,
                isTreadmillLockService = false,
                hasActiveFtmsSession = true,
                isPhoneSportActive = false,
            ),
        )
        assertFalse(
            FtmsTreadmillBridgeHook.shouldRedirectNotificationToTreadmill(
                hasAliveRunningActivity = true,
                isLockScreenService = false,
                isTreadmillLockService = true,
                hasActiveFtmsSession = true,
                isPhoneSportActive = false,
            ),
        )
        // Treadmill-bound LockScreenService (p == true) always redirects while activity is alive.
        assertTrue(
            FtmsTreadmillBridgeHook.shouldRedirectNotificationToTreadmill(
                hasAliveRunningActivity = true,
                isLockScreenService = true,
                isTreadmillLockService = true,
                hasActiveFtmsSession = false,
                isPhoneSportActive = true,
            ),
        )
        // Non-treadmill LockScreenService (p == false) redirects only with active FTMS and no active phone sport.
        assertTrue(
            FtmsTreadmillBridgeHook.shouldRedirectNotificationToTreadmill(
                hasAliveRunningActivity = true,
                isLockScreenService = true,
                isTreadmillLockService = false,
                hasActiveFtmsSession = true,
                isPhoneSportActive = false,
            ),
        )
        assertFalse(
            FtmsTreadmillBridgeHook.shouldRedirectNotificationToTreadmill(
                hasAliveRunningActivity = true,
                isLockScreenService = true,
                isTreadmillLockService = false,
                hasActiveFtmsSession = true,
                isPhoneSportActive = true,
            ),
        )
        assertFalse(
            FtmsTreadmillBridgeHook.shouldRedirectNotificationToTreadmill(
                hasAliveRunningActivity = true,
                isLockScreenService = true,
                isTreadmillLockService = false,
                hasActiveFtmsSession = false,
                isPhoneSportActive = false,
            ),
        )
    }

    @Test
    fun shouldSkipLockScreenServiceRefresh_requiresTreadmillServiceAndAliveRunningActivity() {
        assertTrue(
            FtmsTreadmillBridgeHook.shouldSkipLockScreenServiceRefresh(
                isTreadmillLockService = true,
                hasAliveRunningActivity = true,
            ),
        )
        assertFalse(
            FtmsTreadmillBridgeHook.shouldSkipLockScreenServiceRefresh(
                isTreadmillLockService = false,
                hasAliveRunningActivity = true,
            ),
        )
        assertFalse(
            FtmsTreadmillBridgeHook.shouldSkipLockScreenServiceRefresh(
                isTreadmillLockService = true,
                hasAliveRunningActivity = false,
            ),
        )
    }

    @Test
    fun isTreadmillLockService_checksClassNameAndFieldP() {
        val fixtureClassName = LockScreenServiceFixture::class.java.name
        val treadmillService = LockScreenServiceFixture(p = true)
        val phoneService = LockScreenServiceFixture(p = false)

        assertTrue(FtmsTreadmillBridgeHook.isTreadmillLockService(treadmillService, fixtureClassName))
        assertFalse(FtmsTreadmillBridgeHook.isTreadmillLockService(phoneService, fixtureClassName))
        assertFalse(FtmsTreadmillBridgeHook.isTreadmillLockService(treadmillService))
        assertFalse(FtmsTreadmillBridgeHook.isTreadmillLockService(Any(), fixtureClassName))
    }

    @Test
    fun isPhoneSportActive_failsClosedWhenHostClassMissing() {
        assertTrue(FtmsTreadmillBridgeHook.isPhoneSportActive(javaClass.classLoader!!))
    }

    @Test
    fun isStaleRunningActivity_andShouldSuppressManagerStopOnDestroy() {
        val first = Any()
        val second = Any()
        assertTrue(FtmsTreadmillBridgeHook.isStaleRunningActivity(first, second, isCurrentActiveAlive = true))
        assertFalse(FtmsTreadmillBridgeHook.isStaleRunningActivity(second, second, isCurrentActiveAlive = true))
        assertFalse(FtmsTreadmillBridgeHook.isStaleRunningActivity(first, null, isCurrentActiveAlive = true))
        assertFalse(FtmsTreadmillBridgeHook.isStaleRunningActivity(first, second, isCurrentActiveAlive = false))

        // Stale duplicate suppresses manager.i() even when not changing configurations.
        assertTrue(
            FtmsTreadmillBridgeHook.shouldSuppressManagerStopOnDestroy(
                candidate = first,
                currentActive = second,
                isCurrentActiveAlive = true,
                isChangingConfigurations = false,
            ),
        )
        // Config change / BaseActivity.recreate() suppresses manager.i() even for current active instance.
        assertTrue(
            FtmsTreadmillBridgeHook.shouldSuppressManagerStopOnDestroy(
                candidate = first,
                currentActive = first,
                isCurrentActiveAlive = false,
                isChangingConfigurations = true,
            ),
        )
        // Normal user exit does NOT suppress manager.i().
        assertFalse(
            FtmsTreadmillBridgeHook.shouldSuppressManagerStopOnDestroy(
                candidate = first,
                currentActive = first,
                isCurrentActiveAlive = false,
                isChangingConfigurations = false,
            ),
        )
        assertFalse(
            FtmsTreadmillBridgeHook.shouldSuppressManagerStopOnDestroy(
                candidate = first,
                currentActive = second,
                isCurrentActiveAlive = false,
                isChangingConfigurations = false,
            ),
        )
    }

    @Test
    fun captureAndRestoreRunningSession_preservesActiveSessionAndValidatesManagerSession() {
        val sharedManager = ManagerFixture()
        val sessionHolder = Any()
        val runData = Any()
        sharedManager.i = sessionHolder

        val previous = RunningActivityFixture(
            u = ViewModelFixture(j = sharedManager, k = sessionHolder),
            E = runData,
            F = "跑步中",
            I = "AA:BB:CC:DD:EE:FF",
            C = true,
            L = true,
        )
        val preserved = FtmsTreadmillBridgeHook.captureRunningSession(previous)!!
        assertTrue(preserved.isLocked)
        assertTrue(preserved.isNfc)

        val freshSessionHolder = Any()
        sharedManager.i = freshSessionHolder
        val duplicate = RunningActivityFixture(
            u = ViewModelFixture(j = sharedManager, k = freshSessionHolder),
            E = null,
            F = "",
            I = "",
            C = false,
            L = false,
        )

        FtmsTreadmillBridgeHook.restoreRunningSession(duplicate, preserved)

        assertSame(sessionHolder, duplicate.u.k)
        assertSame(sessionHolder, sharedManager.i)
        assertSame(runData, duplicate.E)
        assertEquals("跑步中", duplicate.F)
        assertEquals("AA:BB:CC:DD:EE:FF", duplicate.I)
        assertTrue(duplicate.C)
        assertTrue(duplicate.L)

        // Reset sharedManager.i to verify restoreRunningSession overwrites it while preserving populated E/F/I.
        sharedManager.i = freshSessionHolder
        val existingRunData = Any()
        val populatedDuplicate = RunningActivityFixture(
            u = ViewModelFixture(j = sharedManager, k = freshSessionHolder),
            E = existingRunData,
            F = "已暂停",
            I = "11:22:33:44:55:66",
            C = false,
            L = false,
        )
        FtmsTreadmillBridgeHook.restoreRunningSession(populatedDuplicate, preserved)
        assertSame(sessionHolder, populatedDuplicate.u.k)
        assertSame(sessionHolder, sharedManager.i)
        assertSame(existingRunData, populatedDuplicate.E)
        assertEquals("已暂停", populatedDuplicate.F)
        assertEquals("11:22:33:44:55:66", populatedDuplicate.I)
        assertTrue(populatedDuplicate.C)
        assertTrue(populatedDuplicate.L)

        // Do not capture when vm.k is null.
        val emptyActivity = RunningActivityFixture(u = ViewModelFixture(j = sharedManager, k = null))
        assertNull(FtmsTreadmillBridgeHook.captureRunningSession(emptyActivity))

        // Do not capture during n6() async save window where manager.i is null or differs from vm.k.
        sharedManager.i = null
        assertNull(FtmsTreadmillBridgeHook.captureRunningSession(previous))

        sharedManager.i = Any()
        assertNull(FtmsTreadmillBridgeHook.captureRunningSession(previous))
    }

    @Test
    fun retirePreviousRunningActivity_detachesObserversCancelsAlarmDismissesDialogAndFinishes() {
        val manager = ManagerFixture()
        val qObs = Any()
        val rObs = Any()
        val sObs = Any()
        val alarm = AlarmSchedulerFixture()
        val showingDialog = DialogFixture(showing = true)
        val previous = RunningActivityFixture(
            u = ViewModelFixture(j = manager, k = Any()),
            Q = qObs,
            R = rObs,
            S = sObs,
            M = alarm,
            H = showingDialog,
        )

        FtmsTreadmillBridgeHook.retirePreviousRunningActivity(previous)

        assertEquals(listOf(qObs), manager.runDataLiveData.removedObservers)
        assertEquals(listOf(rObs), manager.connectStateLiveData.removedObservers)
        assertEquals(listOf(sObs), manager.runStatusLiveData.removedObservers)
        assertEquals(1, alarm.cancelCount)
        assertEquals(1, showingDialog.dismissCount)
        assertEquals(1, previous.finishCount)

        // Hidden dialog should not be dismissed again.
        val hiddenDialog = DialogFixture(showing = false)
        val previousWithHiddenDialog = RunningActivityFixture(
            u = ViewModelFixture(j = manager, k = Any()),
            H = hiddenDialog,
        )
        FtmsTreadmillBridgeHook.retirePreviousRunningActivity(previousWithHiddenDialog)
        assertEquals(0, hiddenDialog.dismissCount)
        assertEquals(1, previousWithHiddenDialog.finishCount)
    }

    class RecordingPostValueLiveData {
        val posted = mutableListOf<Any?>()
        fun postValue(value: Any?) {
            posted += value
        }
    }

    class ConnectManagerFixture(
        @JvmField var a: Any? = null,
        @JvmField var c: Int = 1,
        @JvmField var g: RecordingPostValueLiveData? = RecordingPostValueLiveData(),
    )

    @Test
    fun connectCallbackGuardsIgnoreStaleClientAndHandleNullResultSafely() {
        val oldClient = Any()
        val newClient = Any()
        val manager = ConnectManagerFixture(a = oldClient, c = 2)

        assertFalse(FtmsTreadmillBridgeHook.shouldIgnoreStaleConnectCallback(manager, oldClient))
        assertFalse(FtmsTreadmillBridgeHook.shouldIgnoreStaleConnectCallback(manager, null))

        // After manager.b() swaps manager.a, callbacks for oldClient must be ignored.
        manager.a = newClient
        assertTrue(FtmsTreadmillBridgeHook.shouldIgnoreStaleConnectCallback(manager, oldClient))

        // Non-null result is not intercepted.
        assertFalse(FtmsTreadmillBridgeHook.handleNullConnectResult(manager, Any()))
        assertEquals(2, manager.c)
        assertTrue(manager.g!!.posted.isEmpty())

        // Null result resets manager.c = 0 and posts 0 to manager.g instead of NPEing origCb.
        assertTrue(FtmsTreadmillBridgeHook.handleNullConnectResult(manager, null))
        assertEquals(0, manager.c)
        assertEquals(listOf<Any?>(0), manager.g!!.posted)
    }
}
