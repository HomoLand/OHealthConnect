package io.github.homoland.ohealthconnect.hook.oppo

import android.content.Context
import android.content.ContextWrapper
import com.boohee.scale_sdk.BHScaleManager
import com.heytap.device.ui.weight.scale.boohee.a0
import com.heytap.device.ui.weight.scale.boohee.h0
import com.heytap.health.wallet.utils.j
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.device.*
import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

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
        j.o().ssoid = "keep-alive-account"
        a0.skip = true
        h0.received = null
    }

    @After fun cleanup() {
        OppoAfuRuntime.stopAll()
        j.o().ssoid = "fixture-account-A"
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
            val received = h0.received!!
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
        assertNull(h0.received)
        start(driver)
        val switched = OppoAfuRuntime.background!!
        j.o().ssoid = "other-account"
        driver.history(record); driver.state(true)
        assertFalse(switched.active); assertTrue(states.isEmpty())
        assertNull(h0.received)
    }

    @Test fun queuedRequestFromOldAccountCannotReplaceCurrentTicket() {
        val oldAccount = OppoAccount.key(loader)
        j.o().ssoid = "other-account"
        val current = OppoAfuRuntime.Ticket(OppoAccount.key(loader))
        OppoAfuRuntime.background = current
        val driver = HistoryDriver(XiaomiModels.V2)
        start(driver, oldAccount)
        assertSame(current, OppoAfuRuntime.background); assertTrue(current.active)
        assertEquals(0, driver.starts); assertTrue(states.isEmpty())
    }

    @Test fun runtimePrunesStaleMeasureTicketAndDelegatesHandoffViaDriverInterface() {
        val account = OppoAccount.key(loader)
        val staleTicket = OppoAfuRuntime.Ticket(account, mac, XiaomiModels.MS3001)
        OppoAfuRuntime.measure = staleTicket
        assertFalse(OppoAfuRuntime.hasActiveForegroundFlow())
        assertFalse(staleTicket.active)
        assertNull(OppoAfuRuntime.measure)

        val defaultDriver = Driver(XiaomiModels.S400)
        assertFalse(defaultDriver.prepareHandoffToMeasure(mac))
        assertFalse(defaultDriver.hasPendingHandoff(mac))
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
}
