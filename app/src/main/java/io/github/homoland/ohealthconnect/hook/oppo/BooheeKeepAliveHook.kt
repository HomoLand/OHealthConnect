package io.github.homoland.ohealthconnect.hook.oppo

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.homoland.ohealthconnect.BridgeFormat
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.DeviceDriver
import io.github.homoland.ohealthconnect.device.DeviceRegistry
import io.github.homoland.ohealthconnect.device.HistoryDeviceDriver
import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.store.BridgeBindingStore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal object BooheeKeepAliveHook {
    @Volatile
    private var startingKeepAlive = false

    fun install(cl: ClassLoader) {
        val manager = XposedApi.findClass(cl, OppoHostContract.BH_DEVICE_MANAGER)
        XposedApi.hookAll(manager, "p") { chain ->
            val mac = chain.args.getOrNull(0) as? String
            val context = OppoReflect.context()
            val account = runCatching { OppoAccount.key(cl) }.getOrNull()
            val model = if (mac != null && context != null && account != null) {
                BridgeBindingStore.model(context, account, mac)
            } else {
                null
            }
            val driver = model?.let(DeviceRegistry::byModel)
            if (mac == null || context == null || account == null || driver == null) {
                return@hookAll chain.proceed()
            }
            val target = checkNotNull(chain.thisObject)
            val callback = chain.args.getOrNull(1)
            val body = OppoBodyComposition(cl, OppoObjectFactory(cl))
            body.prepareAsync(target, null, forceRefreshProfile = false) { result ->
                fun reportFalse() {
                    runCatching {
                        callback?.let { OppoReflect.callFirst(it, listOf("invoke"), false) }
                    }
                }
                if (!AutoMeasureLauncher.isAppInForeground() ||
                    AutoMeasureLauncher.isScaleFlowScreenVisible() ||
                    AutoMeasureLauncher.isFtmsFlowActive() ||
                    OppoAfuRuntime.hasActiveForegroundFlow()
                ) {
                    reportFalse()
                    return@prepareAsync
                }
                if (!runCatching { OppoAccount.key(cl) == account }.getOrDefault(false)) {
                    reportFalse()
                    return@prepareAsync
                }
                if (result.isFailure) {
                    if (body.hasHydratedUserProfile(target)) {
                        BridgeLog.i("Bridge keep-alive async prepare failed (${result.exceptionOrNull()?.message}); continuing with hydrated profile")
                    } else {
                        BridgeLog.e("Bridge keep-alive async preparation failed", result.exceptionOrNull())
                        reportFalse()
                        return@prepareAsync
                    }
                }
                startHistory(cl, context, target, account, mac, driver, callback, stopExisting = false, skipPrepare = true)
            }
            null
        }
        for (name in listOf("f", "c")) {
            XposedApi.hookBefore(manager, name) {
                if (startingKeepAlive) return@hookBefore
                val tickets = OppoAfuRuntime.allBackgroundTickets()
                if (tickets.isEmpty()) return@hookBefore
                if (name == "f" &&
                    AutoMeasureLauncher.isAppInForeground() &&
                    !AutoMeasureLauncher.isScaleFlowScreenVisible() &&
                    !AutoMeasureLauncher.isFtmsFlowActive() &&
                    !OppoAfuRuntime.hasActiveForegroundFlow()
                ) {
                    return@hookBefore
                }
                if (tickets.any { t -> t.mac?.let { DeviceRegistry.byModel(t.model)?.hasPendingHandoff(it) } == true }) {
                    return@hookBefore
                }
                OppoReflect.postMain {
                    val currentTickets = OppoAfuRuntime.allBackgroundTickets()
                    if (currentTickets.isNotEmpty() && tickets.any { it in currentTickets }) {
                        if (name == "f" &&
                            AutoMeasureLauncher.isAppInForeground() &&
                            !AutoMeasureLauncher.isScaleFlowScreenVisible() &&
                            !AutoMeasureLauncher.isFtmsFlowActive() &&
                            !OppoAfuRuntime.hasActiveForegroundFlow()
                        ) {
                            return@postMain
                        }
                        if (currentTickets.any { t -> t.mac?.let { DeviceRegistry.byModel(t.model)?.hasPendingHandoff(it) } == true }) {
                            return@postMain
                        }
                        OppoAfuRuntime.stopBackground()
                    }
                }
            }
        }
        for (name in listOf("h", "i")) {
            XposedApi.hookAll(manager, name) { chain ->
                val mac = chain.args.firstOrNull() as? String
                val context = OppoReflect.context()
                val account = runCatching { OppoAccount.key(cl) }.getOrNull()
                if (mac != null && context != null && account != null && BridgeBindingStore.contains(context, account, mac)) {
                    val model = BridgeBindingStore.model(context, account, mac)
                    return@hookAll model?.let { DeviceRegistry.byModel(it)?.isConnected(mac) } == true
                }
                chain.proceed()
            }
        }
        HookInstallState.keepAlive = true
    }

    private const val PROFILE_RETRY_DELAY_MS = 2_000L
    private const val MAX_PROFILE_RETRIES = 3
    private val retryHandler = Handler(Looper.getMainLooper())
    private val keepAliveGen = AtomicLong(0L)
    private val prepareInFlight = AtomicBoolean(false)
    private val retriggerAfterPrepare = AtomicBoolean(false)
    private var pendingProfileRetry: Runnable? = null

    internal fun cancelPendingRetry() {
        keepAliveGen.incrementAndGet()
        retriggerAfterPrepare.set(false)
        pendingProfileRetry?.let(retryHandler::removeCallbacks)
        pendingProfileRetry = null
    }

    internal fun ensureForegroundKeepAlive(cl: ClassLoader, context: Context, retryAttempt: Int = 0) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            OppoReflect.postMain { ensureForegroundKeepAlive(cl, context, retryAttempt) }
            return
        }
        pendingProfileRetry?.let(retryHandler::removeCallbacks)
        pendingProfileRetry = null
        if (OppoAfuRuntime.hasActiveForegroundFlow() ||
            AutoMeasureLauncher.isScaleFlowScreenVisible() ||
            AutoMeasureLauncher.isFtmsFlowActive()
        ) {
            cancelPendingRetry()
            return
        }
        val gen = keepAliveGen.get()
        fun scheduleRetry(reason: String): Boolean {
            if (retryAttempt >= MAX_PROFILE_RETRIES) {
                BridgeLog.i("Bridge keep-alive retry budget exhausted: $reason (attempt=$retryAttempt/$MAX_PROFILE_RETRIES)")
                return false
            }
            BridgeLog.i("Bridge keep-alive deferred: $reason (retry=${retryAttempt + 1}/$MAX_PROFILE_RETRIES)")
            val next = Runnable {
                pendingProfileRetry = null
                if (AutoMeasureLauncher.isAppInForeground() &&
                    !AutoMeasureLauncher.isScaleFlowScreenVisible() &&
                    !AutoMeasureLauncher.isFtmsFlowActive() &&
                    !OppoAfuRuntime.hasActiveForegroundFlow()
                ) {
                    ensureForegroundKeepAlive(cl, context, retryAttempt + 1)
                }
            }
            pendingProfileRetry = next
            retryHandler.postDelayed(next, PROFILE_RETRY_DELAY_MS)
            return true
        }

        val account = runCatching { OppoAccount.key(cl) }.getOrNull()
        if (account == null) {
            scheduleRetry("host account not ready yet")
            return
        }
        val bound = BridgeBindingStore.devices(context, account)
        if (bound.isEmpty()) return
        val candidates = bound.entries.mapNotNull { (mac, model) ->
            val driver = DeviceRegistry.byModel(model) as? HistoryDeviceDriver ?: return@mapNotNull null
            Triple(mac, model, driver)
        }.sortedByDescending { it.second == XiaomiModels.MS3001 }
        if (candidates.isEmpty()) return

        val missingCandidates = candidates.filter { (mac, model, driver) ->
            val existing = OppoAfuRuntime.backgroundTicket(mac)
            !(existing?.active == true &&
                existing.account == account &&
                existing.model == model &&
                existing.mac.equals(mac, ignoreCase = true) &&
                driver.hasSession(mac))
        }
        if (missingCandidates.isEmpty()) return

        val bhManager = OppoAfuRuntime.resolveBhDeviceManager(cl)
        if (bhManager == null) {
            scheduleRetry("Boohee device manager not ready yet")
            return
        }
        val body = OppoBodyComposition(cl, OppoObjectFactory(cl))
        fun finishAfterPrepare(prepared: Boolean) {
            if (keepAliveGen.get() != gen) return
            if (!AutoMeasureLauncher.isAppInForeground() ||
                AutoMeasureLauncher.isScaleFlowScreenVisible() ||
                AutoMeasureLauncher.isFtmsFlowActive() ||
                OppoAfuRuntime.hasActiveForegroundFlow()
            ) {
                return
            }
            if (runCatching { OppoAccount.key(cl) == account }.getOrDefault(false).not()) return
            if (!prepared) {
                scheduleRetry("host user profile preparation failed")
                return
            }
            if (!body.hasHydratedUserProfile(bhManager)) {
                if (scheduleRetry("host user profile not hydrated yet")) return
                BridgeLog.i("Bridge keep-alive proceeding with fallback user profile after retries exhausted")
            }
            val currentMissing = candidates.filter { (mac, model, driver) ->
                val existing = OppoAfuRuntime.backgroundTicket(mac)
                !(existing?.active == true &&
                    existing.account == account &&
                    existing.model == model &&
                    existing.mac.equals(mac, ignoreCase = true) &&
                    driver.hasSession(mac))
            }
            if (currentMissing.isEmpty()) return
            val hadActiveBackground = candidates.any { (mac, model, driver) ->
                val existing = OppoAfuRuntime.backgroundTicket(mac)
                existing?.active == true &&
                    existing.account == account &&
                    existing.model == model &&
                    existing.mac.equals(mac, ignoreCase = true) &&
                    driver.hasSession(mac)
            }
            currentMissing.forEachIndexed { index, (mac, _, driver) ->
                startHistory(
                    cl = cl,
                    context = context,
                    manager = bhManager,
                    account = account,
                    mac = mac,
                    driver = driver,
                    onState = null,
                    stopExisting = !hadActiveBackground && index == 0,
                    skipPrepare = true,
                )
            }
        }
        if (body.hasHydratedUserProfile(bhManager)) {
            finishAfterPrepare(true)
            return
        }
        if (!prepareInFlight.compareAndSet(false, true)) {
            retriggerAfterPrepare.set(true)
            BridgeLog.i("Bridge keep-alive prepare already in flight; scheduling retrigger")
            return
        }
        body.prepareAsync(bhManager, null, forceRefreshProfile = false) { result ->
            val prepared = try {
                if (result.isFailure) {
                    BridgeLog.e("Bridge keep-alive async prepare failed", result.exceptionOrNull())
                }
                result.isSuccess
            } finally {
                prepareInFlight.set(false)
            }
            finishAfterPrepare(prepared)
            if (retriggerAfterPrepare.getAndSet(false) &&
                AutoMeasureLauncher.isAppInForeground() &&
                !AutoMeasureLauncher.isScaleFlowScreenVisible() &&
                !AutoMeasureLauncher.isFtmsFlowActive() &&
                !OppoAfuRuntime.hasActiveForegroundFlow()
            ) {
                ensureForegroundKeepAlive(cl, context, retryAttempt = 0)
            }
        }
    }

    internal fun startHistory(
        cl: ClassLoader,
        context: Context,
        manager: Any,
        account: String,
        mac: String,
        driver: DeviceDriver,
        onState: Any?,
        stopExisting: Boolean = true,
        skipPrepare: Boolean = false,
    ) {
        if (try { OppoAccount.key(cl) != account } catch (_: Exception) { true }) return
        fun reportCurrent() {
            onState?.let { OppoReflect.callFirst(it, listOf("invoke"), driver.isConnected(mac)) }
        }
        if (OppoAfuRuntime.hasActiveForegroundFlow()) {
            reportCurrent()
            return
        }
        if (driver !is HistoryDeviceDriver) {
            if (stopExisting) OppoAfuRuntime.stopBackground()
            reportCurrent()
            return
        }
        val normMac = BridgeFormat.normalizeMacKey(mac)
        val current = OppoAfuRuntime.backgroundTicket(mac)
        if (current?.active == true &&
            current.account == account &&
            current.model == driver.model &&
            current.mac.equals(mac, true) &&
            driver.hasSession(mac)
        ) {
            reportCurrent()
            return
        }
        if (stopExisting) {
            OppoAfuRuntime.stopBackground()
        } else {
            OppoAfuRuntime.backgrounds.remove(normMac)?.cancel()
        }
        val ticket = OppoAfuRuntime.Ticket(account, mac, driver.model)
        var lastState: Boolean? = null
        fun report(connected: Boolean) {
            if (ticket.valid(cl) && lastState != connected) {
                lastState = connected
                runCatching {
                    onState?.let { OppoReflect.callFirst(it, listOf("invoke"), connected) }
                }.onFailure { err ->
                    BridgeLog.e("Bridge background state callback failed", err)
                }
            }
        }
        try {
            // Native stop also cancels our background ticket, so install the new owner afterwards.
            if (stopExisting) {
                startingKeepAlive = true
                try {
                    OppoReflect.callFirst(manager, listOf("f", "forceStopKeepAlive"), "Bridge history transport")
                } finally {
                    startingKeepAlive = false
                }
            }
            OppoAfuRuntime.backgrounds[normMac] = ticket
            if (OppoAfuRuntime.background == null || stopExisting) {
                OppoAfuRuntime.background = ticket
            }
            val body = OppoBodyComposition(cl, OppoObjectFactory(cl))
            if (!skipPrepare) {
                body.prepare(manager, null)
            }
            driver.receiveHistory(
                context,
                mac,
                body.currentUserProfile(manager),
                { record ->
                    if (ticket.valid(cl)) {
                        runCatching {
                            body.importHistory(manager, mac, record, deviceModel = driver.model)
                        }.onFailure { err ->
                            BridgeLog.e("Bridge background history import failed", err)
                        }
                    }
                },
                ::report,
                { error ->
                    runCatching {
                        if (ticket.valid(cl)) {
                            ticket.gaveUp = true
                            BridgeLog.e("Bridge background history failed", error)
                            report(false)
                        }
                    }.onFailure { err ->
                        BridgeLog.e("Bridge background error callback failed", err)
                    }
                },
            )
        } catch (error: Exception) {
            if (ticket.valid(cl)) {
                ticket.active = false
                ticket.gaveUp = true
                BridgeLog.e("Bridge background preparation failed", error)
                runCatching {
                    onState?.let { OppoReflect.callFirst(it, listOf("invoke"), false) }
                }
            } else {
                ticket.active = false
                OppoAfuRuntime.backgrounds.remove(normMac, ticket)
                if (OppoAfuRuntime.background === ticket) OppoAfuRuntime.background = null
            }
        }
    }
}
