package io.github.homoland.ohealthconnect.hook.oppo

import android.content.Context
import android.content.ContextWrapper
import com.boohee.scale_sdk.BHScaleManager
import com.heytap.device.ui.weight.scale.boohee.g0
import com.heytap.device.ui.weight.scale.boohee.z
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.device.*
import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class BooheeKeepAliveTest {
    class Manager {
        var manager: BHScaleManager? = null
        var stops = 0
        var allowInit = true
        fun forceStopKeepAlive(reason: String) { stops++; OppoAfuRuntime.stopBackground() }
        companion object {
            @JvmStatic fun e(m: Manager): Boolean {
                if (m.allowInit) m.manager = BHScaleManager()
                return m.allowInit
            }
            @JvmStatic fun n(tag: String?) {}
        }
    }

    private open class Driver(override val model: String) : DeviceDriver {
        var connected = false
        override fun isConnected(mac: String) = connected
        override fun scan(context: Context, timeoutMs: Long, onDevice: (BridgeDevice) -> Unit, onTimeout: () -> Unit, onError: (Throwable) -> Unit): () -> Unit = error("Unexpected scan")
        override fun verifyForBind(context: Context, mac: String, onSuccess: () -> Unit, onError: (Throwable) -> Unit): Unit = error("Unexpected bind")
        override fun measure(context: Context, mac: String, profile: UserProfile, onLiveWeight: (Double) -> Unit, onFinal: (MeasurementRecord) -> Unit, onHistory: (MeasurementRecord) -> Unit, onError: (Throwable) -> Unit): Unit = error("Unexpected measure")
        override fun disconnect(mac: String) { connected = false }
    }

    private class HistoryDriver(model: String) : Driver(model), HistoryDeviceDriver {
        var starts = 0
        var session = false
        lateinit var state: (Boolean) -> Unit
        lateinit var history: (MeasurementRecord) -> Unit
        lateinit var failure: (Throwable) -> Unit
        override fun hasSession(mac: String) = session
        override fun receiveHistory(context: Context, mac: String, profile: UserProfile, onHistory: (MeasurementRecord) -> Unit, onConnected: (Boolean) -> Unit, onError: (Throwable) -> Unit) {
            starts++; session = true
            state = { connected = it; onConnected(it) }
            history = onHistory; failure = onError
        }
    }

    private val loader = javaClass.classLoader!!
    private val context = ContextWrapper(null)
    private val mac = "AA:BB:CC:DD:EE:FF"
    private val manager = Manager()
    private val states = mutableListOf<Boolean>()
    private val onState: (Boolean) -> Unit = { states += it }
    private val record = MeasurementRecord(1000, 61.0, null)

    @Before fun reset() {
        OppoAfuRuntime.stopAll()
        qg.a.h().ssoid = "keep-alive-account"
        z.skip = true
        g0.received = null
    }

    @After fun cleanup() {
        OppoAfuRuntime.stopAll()
        qg.a.h().ssoid = "fixture-account-A"
    }

    private fun start(driver: DeviceDriver, account: String = OppoAccount.key(loader)) =
        BooheeKeepAliveHook.startHistory(loader, context, manager, account, mac, driver, onState)

    @Test fun historyModelsStartHistoryReportStateAndRetainModel() {
        for (model in listOf(BridgeConstants.AFU_MODEL, XiaomiModels.V1, XiaomiModels.V2, XiaomiModels.S800)) {
            val driver = HistoryDriver(model)
            start(driver)
            assertEquals(1, driver.starts)
            assertEquals(model, OppoAfuRuntime.background!!.model)
            driver.state(true); driver.history(record); driver.state(false)
            val received = g0.received!!
            assertTrue(received.isHistory)
            assertEquals(model, received.deviceModel.deviceModel)
            assertEquals(listOf(true, false), states)
            assertFalse(OppoAfuRuntime.background!!.gaveUp)
            states.clear(); OppoAfuRuntime.stopBackground()
        }
    }

    @Test fun repeatedKeepAliveReusesActiveHistoryTransport() {
        val driver = HistoryDriver(XiaomiModels.V2)
        start(driver); driver.state(true); start(driver)
        assertEquals(1, driver.starts); assertEquals(1, manager.stops)
        assertEquals(listOf(true, true), states)
    }

    @Test fun foregroundScanAndBindKeepOwnershipAndCompleteCallback() {
        val driver = HistoryDriver(XiaomiModels.V1).apply { connected = true }
        OppoAfuRuntime.bind = OppoAfuRuntime.Ticket(OppoAccount.key(loader))
        start(driver)
        OppoAfuRuntime.stopBind()
        OppoAfuRuntime.scans[manager] = OppoAfuRuntime.Ticket(OppoAccount.key(loader))
        start(driver)
        assertEquals(0, driver.starts); assertEquals(0, manager.stops)
        assertEquals(listOf(true, true), states)
    }

    @Test fun nonHistoryDriverReportsActualStateAndAllRegisteredDriversSupportHistory() {
        val driver = Driver(XiaomiModels.S400)
        start(driver); driver.connected = true; start(driver)
        assertEquals(listOf(false, true), states)
        assertNull(OppoAfuRuntime.background); assertEquals(0, manager.stops)
        assertTrue(DeviceRegistry.byModel(XiaomiModels.S200) is HistoryDeviceDriver)
        assertTrue(DeviceRegistry.byModel(XiaomiModels.S400) is HistoryDeviceDriver)
        assertTrue(DeviceRegistry.byModel(XiaomiModels.S400_PRO) is HistoryDeviceDriver)
        assertTrue(DeviceRegistry.byModel(XiaomiModels.S800) is HistoryDeviceDriver)
        assertTrue(DeviceRegistry.byModel(XiaomiModels.MS3001) is HistoryDeviceDriver)
        assertTrue(DeviceRegistry.byModel(XiaomiModels.V1) is HistoryDeviceDriver)
        assertTrue(DeviceRegistry.byModel(XiaomiModels.V2) is HistoryDeviceDriver)
        assertTrue(DeviceRegistry.afu() is HistoryDeviceDriver)
    }

    @Test fun disconnectThenFailureReportsFalseOnceAndMarksGiveUp() {
        val driver = HistoryDriver(XiaomiModels.V2)
        start(driver); driver.state(true); driver.state(false)
        driver.failure(IllegalStateException("fixture disconnect"))
        assertEquals(listOf(true, false), states)
        assertTrue(OppoAfuRuntime.background!!.gaveUp)
    }

    @Test fun preparationFailureReportsDisconnectedWithoutStartingDriver() {
        manager.allowInit = false
        val driver = HistoryDriver(XiaomiModels.V1)
        start(driver)
        assertEquals(0, driver.starts); assertEquals(listOf(false), states)
        assertTrue(OppoAfuRuntime.background!!.gaveUp)
    }

    @Test fun cancellationAndAccountSwitchRejectLateHistoryAndState() {
        val driver = HistoryDriver(XiaomiModels.V1)
        start(driver)
        val ticket = OppoAfuRuntime.background!!
        OppoAfuRuntime.stopBackground()
        driver.state(true); driver.history(record); driver.failure(IllegalStateException("late"))
        assertFalse(ticket.active); assertTrue(states.isEmpty())
        assertNull(g0.received)
        start(driver)
        val switched = OppoAfuRuntime.background!!
        qg.a.h().ssoid = "other-account"
        driver.history(record); driver.state(true)
        assertFalse(switched.active); assertTrue(states.isEmpty())
        assertNull(g0.received)
    }

    @Test fun queuedRequestFromOldAccountCannotReplaceCurrentTicket() {
        val oldAccount = OppoAccount.key(loader)
        qg.a.h().ssoid = "other-account"
        val current = OppoAfuRuntime.Ticket(OppoAccount.key(loader))
        OppoAfuRuntime.background = current
        val driver = HistoryDriver(XiaomiModels.V2)
        start(driver, oldAccount)
        assertSame(current, OppoAfuRuntime.background); assertTrue(current.active)
        assertEquals(0, driver.starts); assertTrue(states.isEmpty())
    }

    @Test fun runtimePrunesStaleMeasureTicketAndDelegatesHandoffViaDriverInterface() {
        val account = OppoAccount.key(loader)
        val preparingTicket = OppoAfuRuntime.Ticket(account, mac, XiaomiModels.MS3001).apply {
            preparing = true
        }
        OppoAfuRuntime.measure = preparingTicket
        assertTrue(OppoAfuRuntime.hasActiveForegroundFlow())
        assertTrue(preparingTicket.active)
        assertSame(preparingTicket, OppoAfuRuntime.measure)

        preparingTicket.preparing = false
        assertFalse(OppoAfuRuntime.hasActiveForegroundFlow())
        assertFalse(preparingTicket.active)
        assertNull(OppoAfuRuntime.measure)

        val defaultDriver = Driver(XiaomiModels.S400)
        assertFalse(defaultDriver.prepareHandoffToMeasure(mac))
        assertFalse(defaultDriver.hasPendingHandoff(mac))
        defaultDriver.releasePendingHandoff(mac)
    }

    @Test fun multiScaleKeepAliveTracksMultipleBackgroundTicketsAndStopsAllTogether() {
        val account = OppoAccount.key(loader)
        val mac1 = "AA:BB:CC:DD:EE:01"
        val mac2 = "AA:BB:CC:DD:EE:02"
        val d1 = HistoryDriver(XiaomiModels.MS3001)
        val d2 = HistoryDriver(XiaomiModels.S800)

        BooheeKeepAliveHook.startHistory(loader, context, manager, account, mac1, d1, onState, stopExisting = true)
        BooheeKeepAliveHook.startHistory(loader, context, manager, account, mac2, d2, onState, stopExisting = false)

        assertEquals(1, d1.starts)
        assertEquals(1, d2.starts)
        assertEquals(1, manager.stops)
        assertNotNull(OppoAfuRuntime.backgroundTicket(mac1))
        assertNotNull(OppoAfuRuntime.backgroundTicket(mac2))
        assertEquals(2, OppoAfuRuntime.allBackgroundTickets().size)

        OppoAfuRuntime.stopBackground()
        assertTrue(OppoAfuRuntime.allBackgroundTickets().isEmpty())
        assertNull(OppoAfuRuntime.background)
        assertFalse(d1.connected)
        assertFalse(d2.connected)
    }

    class TrackingManager {
        var manager: BHScaleManager? = null
        var prepareCalls = AtomicInteger(0)
        var prepareThreadName = AtomicReference<String?>(null)
        var onEnter: (() -> Unit)? = null
        var errorToThrow: Throwable? = null
        companion object {
            @JvmStatic fun e(m: TrackingManager): Boolean {
                m.prepareCalls.incrementAndGet()
                m.prepareThreadName.set(Thread.currentThread().name)
                m.onEnter?.invoke()
                m.errorToThrow?.let { throw it }
                m.manager = BHScaleManager()
                return true
            }
            @JvmStatic fun n(tag: String?) {}
        }
    }

    @Test fun prepareAsyncRunsOffCallerThreadSkipsWhenHydratedAndRefreshesWhenForced() {
        val body = OppoBodyComposition(loader, OppoObjectFactory(loader))
        val prevExec = OppoBodyComposition.prepareExecutorOverride
        val prevDispatch = OppoBodyComposition.mainDispatcherOverride
        val slowExec = Executors.newSingleThreadExecutor { r -> Thread(r, "test-slow-prepare").apply { isDaemon = true } }
        try {
            OppoBodyComposition.mainDispatcherOverride = { it() }

            // 1. Runs off caller thread when not yet hydrated.
            val callerThread = Thread.currentThread().name
            val tracking = TrackingManager()
            val latch1 = CountDownLatch(1)
            val res1 = AtomicReference<Result<Unit>>()
            body.prepareAsync(tracking, null, forceRefreshProfile = false) { r ->
                res1.set(r)
                latch1.countDown()
            }
            assertTrue(latch1.await(2, TimeUnit.SECONDS))
            assertTrue(res1.get()!!.isSuccess)
            assertEquals(1, tracking.prepareCalls.get())
            assertNotEquals(callerThread, tracking.prepareThreadName.get())

            // 2. Skips prepare() when already hydrated and forceRefreshProfile = false.
            val latch2 = CountDownLatch(1)
            val res2 = AtomicReference<Result<Unit>>()
            body.prepareAsync(tracking, null, forceRefreshProfile = false) { r ->
                res2.set(r)
                latch2.countDown()
            }
            assertTrue(latch2.await(2, TimeUnit.SECONDS))
            assertTrue(res2.get()!!.isSuccess)
            assertEquals(1, tracking.prepareCalls.get())

            // 3. forceRefreshProfile = true refreshes an already-hydrated manager.
            val latchRefresh = CountDownLatch(1)
            val resRefresh = AtomicReference<Result<Unit>>()
            body.prepareAsync(tracking, null, forceRefreshProfile = true) { r ->
                resRefresh.set(r)
                latchRefresh.countDown()
            }
            assertTrue(latchRefresh.await(2, TimeUnit.SECONDS))
            assertTrue(resRefresh.get()!!.isSuccess)
            assertEquals(2, tracking.prepareCalls.get())

            // 4. Delivers thrown exception once as Result.failure.
            val failing = TrackingManager().apply { errorToThrow = IllegalStateException("prepare boom") }
            val failCalls = AtomicInteger(0)
            val failLatch = CountDownLatch(1)
            val failRes = AtomicReference<Result<Unit>>()
            body.prepareAsync(failing, null, forceRefreshProfile = true) { r ->
                failCalls.incrementAndGet()
                failRes.set(r)
                failLatch.countDown()
            }
            assertTrue(failLatch.await(2, TimeUnit.SECONDS))
            assertEquals(1, failCalls.get())
            assertTrue(failRes.get()!!.isFailure)
            assertTrue(failRes.get()!!.exceptionOrNull() is IllegalStateException)
            assertEquals("prepare boom", failRes.get()!!.exceptionOrNull()?.message)

            // 5. Delivers TimeoutException once when queued task sits past timeoutMs.
            OppoBodyComposition.prepareExecutorOverride = slowExec
            val queued = TrackingManager()
            val queuedCalls = AtomicInteger(0)
            val queuedLatch = CountDownLatch(1)
            val queuedRes = AtomicReference<Result<Unit>>()
            val gate = CountDownLatch(1)
            val drainLatch = CountDownLatch(1)
            slowExec.execute { runCatching { gate.await(5, TimeUnit.SECONDS) } }
            try {
                body.prepareAsync(queued, null, forceRefreshProfile = true, timeoutMs = 50L) { r ->
                    queuedCalls.incrementAndGet()
                    queuedRes.set(r)
                    queuedLatch.countDown()
                }
                assertTrue(queuedLatch.await(2, TimeUnit.SECONDS))
                assertTrue(queuedRes.get()!!.isFailure)
                assertTrue(queuedRes.get()!!.exceptionOrNull() is TimeoutException)
            } finally {
                gate.countDown()
                slowExec.execute { drainLatch.countDown() }
            }
            assertTrue(drainLatch.await(2, TimeUnit.SECONDS))
            assertEquals(1, queuedCalls.get())
        } finally {
            slowExec.shutdownNow()
            OppoBodyComposition.prepareExecutorOverride = prevExec
            OppoBodyComposition.mainDispatcherOverride = prevDispatch
        }
    }

    @Test fun prepareExecutorRunsTwoBlockingTasksConcurrently() {
        val body = OppoBodyComposition(loader, OppoObjectFactory(loader))
        val prevExec = OppoBodyComposition.prepareExecutorOverride
        val prevDispatch = OppoBodyComposition.mainDispatcherOverride
        val bothEntered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val done = CountDownLatch(2)
        val results = listOf(AtomicReference<Result<Unit>>(), AtomicReference<Result<Unit>>())
        try {
            OppoBodyComposition.prepareExecutorOverride = null
            OppoBodyComposition.mainDispatcherOverride = { it() }
            val m1 = TrackingManager().apply {
                onEnter = {
                    bothEntered.countDown()
                    release.await(2, TimeUnit.SECONDS)
                }
            }
            val m2 = TrackingManager().apply {
                onEnter = {
                    bothEntered.countDown()
                    release.await(2, TimeUnit.SECONDS)
                }
            }
            body.prepareAsync(m1, null, forceRefreshProfile = true, timeoutMs = 3_000L) { r ->
                results[0].set(r)
                done.countDown()
            }
            body.prepareAsync(m2, null, forceRefreshProfile = true, timeoutMs = 3_000L) { r ->
                results[1].set(r)
                done.countDown()
            }
            assertTrue("prepareExecutor must run 2 blocking tasks concurrently", bothEntered.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            OppoBodyComposition.prepareExecutorOverride = prevExec
            OppoBodyComposition.mainDispatcherOverride = prevDispatch
        }
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertTrue(results[0].get()!!.isSuccess)
        assertTrue(results[1].get()!!.isSuccess)
    }

    @Test fun prepareAsyncActiveTaskTimeoutCancelsAndDeliversOnce() {
        val body = OppoBodyComposition(loader, OppoObjectFactory(loader))
        val prevExec = OppoBodyComposition.prepareExecutorOverride
        val prevDispatch = OppoBodyComposition.mainDispatcherOverride
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val workerFinished = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val res = AtomicReference<Result<Unit>>()
        val callbackLatch = CountDownLatch(1)
        try {
            OppoBodyComposition.prepareExecutorOverride = null
            OppoBodyComposition.mainDispatcherOverride = { it() }
            val hanging = TrackingManager().apply {
                onEnter = {
                    entered.countDown()
                    try {
                        gate.await(5, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        // Expected on watchdog cancel(true)
                    } finally {
                        workerFinished.countDown()
                    }
                }
            }
            body.prepareAsync(hanging, null, forceRefreshProfile = true, timeoutMs = 50L) { r ->
                calls.incrementAndGet()
                res.set(r)
                callbackLatch.countDown()
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(callbackLatch.await(2, TimeUnit.SECONDS))
            assertTrue(res.get()!!.isFailure)
            assertTrue(res.get()!!.exceptionOrNull() is TimeoutException)
            assertTrue("Watchdog should interrupt hanging task", workerFinished.await(2, TimeUnit.SECONDS))
            assertEquals(1, calls.get())
        } finally {
            gate.countDown()
            OppoBodyComposition.prepareExecutorOverride = prevExec
            OppoBodyComposition.mainDispatcherOverride = prevDispatch
        }
    }

    @Test fun measureHookFallbackAndAbortGuardsPreventStaleProfileAndBindKill() {
        assertFalse(BooheeMeasureHook.canUseHydratedFallback(false, "acct-a", null, "acct-a", null))
        assertFalse(BooheeMeasureHook.canUseHydratedFallback(true, "acct-b", null, "acct-a", null))
        assertFalse(BooheeMeasureHook.canUseHydratedFallback(true, "acct-b", "", "acct-a", ""))
        assertFalse(BooheeMeasureHook.canUseHydratedFallback(true, "acct-b", "", "acct-a", "kid"))
        assertFalse(BooheeMeasureHook.canUseHydratedFallback(true, "acct-a", null, null, null))
        assertFalse(BooheeMeasureHook.canUseHydratedFallback(true, "acct-a", null, "acct-a", "kid"))
        assertFalse(BooheeMeasureHook.canUseHydratedFallback(true, "acct-a", "kid", "acct-a", null))
        assertFalse(BooheeMeasureHook.canUseHydratedFallback(true, "acct-a", "kid-2", "acct-a", "kid-1"))

        assertTrue(BooheeMeasureHook.canUseHydratedFallback(true, "acct-a", null, "acct-a", null))
        assertTrue(BooheeMeasureHook.canUseHydratedFallback(true, "acct-a", "", "acct-a", null))
        assertTrue(BooheeMeasureHook.canUseHydratedFallback(true, "acct-a", null, "acct-a", ""))
        assertTrue(BooheeMeasureHook.canUseHydratedFallback(true, "acct-a", "", "acct-a", ""))
        assertTrue(BooheeMeasureHook.canUseHydratedFallback(true, "acct-a", "kid-1", "acct-a", "kid-1"))

        assertFalse(BooheeMeasureHook.shouldResetHostStateOnMeasureAbort(isCurrentGen = true, hasActiveForegroundFlow = true))
        assertFalse(BooheeMeasureHook.shouldResetHostStateOnMeasureAbort(isCurrentGen = false, hasActiveForegroundFlow = true))
        assertFalse(BooheeMeasureHook.shouldResetHostStateOnMeasureAbort(isCurrentGen = false, hasActiveForegroundFlow = false))
        assertTrue(BooheeMeasureHook.shouldResetHostStateOnMeasureAbort(isCurrentGen = true, hasActiveForegroundFlow = false))
    }
}
