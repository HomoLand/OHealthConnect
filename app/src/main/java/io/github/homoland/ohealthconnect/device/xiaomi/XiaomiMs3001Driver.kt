package io.github.homoland.ohealthconnect.device.xiaomi

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.homoland.ohealthconnect.BridgeFormat
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.BridgeDevice
import io.github.homoland.ohealthconnect.device.DeviceDriver
import io.github.homoland.ohealthconnect.device.HistoryDeviceDriver
import io.github.homoland.ohealthconnect.device.MeasurementRecord
import io.github.homoland.ohealthconnect.device.UserProfile
import io.github.homoland.ohealthconnect.hook.oppo.AutoMeasureLauncher
import io.github.homoland.ohealthconnect.hook.oppo.OppoAccount
import io.github.homoland.ohealthconnect.store.HostCredentialCache
import io.github.homoland.ohealthconnect.xiaomi.EcoCredentialResult
import io.github.homoland.ohealthconnect.xiaomi.MiHomeBridgeClient
import io.github.homoland.ohealthconnect.xiaomi.MiHomeFailure
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal class XiaomiMs3001Driver : DeviceDriver, HistoryDeviceDriver {
    override val model: String = XiaomiModels.MS3001

    private class MeasureSession {
        val cancelled = AtomicBoolean(false)
        val delivered = AtomicBoolean(false)
        @Volatile var bleConnected = false
        val main = Handler(Looper.getMainLooper())
        var cancelCred: (() -> Unit)? = null
        var gattSession: Ms3001GattSession? = null
        var cancelCloud: (() -> Unit)? = null
        var pollTask: Runnable? = null
        var timeoutTask: Runnable? = null

        fun stop() {
            cancelled.set(true)
            bleConnected = false
            pollTask?.let(main::removeCallbacks)
            pollTask = null
            timeoutTask?.let(main::removeCallbacks)
            timeoutTask = null
            cancelCred?.invoke()
            cancelCred = null
            gattSession?.disconnect()
            gattSession = null
            cancelCloud?.invoke()
            cancelCloud = null
        }
    }

    private class HistorySession {
        @Volatile var active = true
        @Volatile var connected = false
        var cancelCloud: (() -> Unit)? = null
        var gattSession: Ms3001GattSession? = null

        fun stop() {
            active = false
            connected = false
            cancelCloud?.invoke()
            cancelCloud = null
            gattSession?.disconnect()
            gattSession = null
        }
    }

    private val measureSessions = ConcurrentHashMap<String, MeasureSession>()
    private val historySessions = ConcurrentHashMap<String, HistorySession>()
    private val pendingHandoff = ConcurrentHashMap<String, Ms3001GattSession>()
    private val handoffExpiryTasks = ConcurrentHashMap<String, Runnable>()
    private val handoffHandler = Handler(Looper.getMainLooper())
    private val lastCloudSyncMs = ConcurrentHashMap<String, Long>()
    private val lastImportedSec = ConcurrentHashMap<String, Long>()
    private val lastDeliveredSec = ConcurrentHashMap<String, Long>()

    private fun norm(mac: String) = BridgeFormat.normalizeMacKey(mac)

    private fun cancelHandoffExpiryLocked(key: String) {
        handoffExpiryTasks.remove(key)?.let(handoffHandler::removeCallbacks)
    }

    private fun scheduleHandoffExpiryLocked(key: String, session: Ms3001GattSession) {
        cancelHandoffExpiryLocked(key)
        val expiry = object : Runnable {
            override fun run() {
                val shouldDisconnect = synchronized(pendingHandoff) {
                    handoffExpiryTasks.remove(key, this)
                    pendingHandoff.remove(key, session)
                }
                if (shouldDisconnect) {
                    session.disconnect()
                }
            }
        }
        handoffExpiryTasks[key] = expiry
        handoffHandler.postDelayed(expiry, HANDOFF_EXPIRE_MS)
    }

    override fun prepareHandoffToMeasure(mac: String): Boolean {
        val key = norm(mac)
        val replaced: Ms3001GattSession?
        synchronized(pendingHandoff) {
            val existing = pendingHandoff[key]
            if (existing?.connected == true) {
                scheduleHandoffExpiryLocked(key, existing)
                return true
            }
            val hs = historySessions[key] ?: return false
            val gs = hs.gattSession ?: return false
            if (!gs.connected) return false
            hs.gattSession = null
            gs.enterHandoff()
            replaced = pendingHandoff.put(key, gs)
            scheduleHandoffExpiryLocked(key, gs)
        }
        replaced?.disconnect()
        BridgeLog.i("MS3001 prepared keep-alive GATT handoff for measurement")
        return true
    }

    override fun releasePendingHandoff(mac: String) {
        val key = norm(mac)
        val removed = synchronized(pendingHandoff) {
            cancelHandoffExpiryLocked(key)
            pendingHandoff.remove(key)
        }
        removed?.disconnect()
    }

    override fun hasPendingHandoff(mac: String): Boolean = pendingHandoff[norm(mac)]?.connected == true

    override fun hasSession(mac: String): Boolean {
        val key = norm(mac)
        return measureSessions.containsKey(key) || historySessions[key]?.active == true
    }

    override fun isConnected(mac: String): Boolean {
        val key = norm(mac)
        return measureSessions[key]?.bleConnected == true || historySessions[key]?.connected == true
    }

    override fun scan(
        context: Context,
        timeoutMs: Long,
        onDevice: (BridgeDevice) -> Unit,
        onTimeout: () -> Unit,
        onError: (Throwable) -> Unit,
    ): () -> Unit = MiHomeBridgeClient.scan(context, model, onDevice, onTimeout, onError)

    private fun resolveEcoCredential(
        context: Context,
        mac: String,
        forceRefresh: Boolean,
        done: (EcoCredentialResult, Boolean) -> Unit,
        failed: (Throwable) -> Unit,
    ): () -> Unit {
        val account = runCatching { OppoAccount.key(context.classLoader) }.getOrNull()
        if (!forceRefresh && account != null) {
            val cached = runCatching { HostCredentialCache.getEco(context, account, mac) }.getOrNull()
            if (cached != null) {
                BridgeLog.i("MS3001 using locally cached Eco BLE credential (cache-first)")
                done(cached, true)
                return {}
            }
        }
        val cachedFallback = { err: Throwable ->
            val cached = account?.let { runCatching { HostCredentialCache.getEco(context, it, mac) }.getOrNull() }
            if (!forceRefresh && cached != null) {
                BridgeLog.i("MS3001 falling back to locally cached Eco BLE credential (${err.javaClass.simpleName})")
                done(cached, true)
                true
            } else {
                false
            }
        }
        return try {
            MiHomeBridgeClient.ecoCredential(
                context,
                mac,
                model,
                done = { cred ->
                    if (account != null) runCatching { HostCredentialCache.putEco(context, account, mac, cred) }
                    done(cred, false)
                },
                failed = { err ->
                    if (!cachedFallback(err)) failed(err)
                },
            )
        } catch (error: Exception) {
            if (!cachedFallback(error)) failed(error)
            ({})
        }
    }

    override fun verifyForBind(
        context: Context,
        mac: String,
        onSuccess: () -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        val key = norm(mac)
        val cancelled = AtomicBoolean(false)
        val session = HistorySession().also { historySessions.put(key, it)?.stop() }
        try {
            session.cancelCloud = resolveEcoCredential(
                context,
                mac,
                forceRefresh = true,
                done = { cred, _ ->
                    cred.token.fill(0)
                    cred.fallbackToken?.fill(0)
                    if (cancelled.get() || !session.active) return@resolveEcoCredential
                    historySessions.remove(key, session)
                    BridgeLog.i("MS3001 verified for bind via Mi Fitness Eco BLE credential")
                    onSuccess()
                },
                failed = { err ->
                    if (cancelled.get() || !session.active) return@resolveEcoCredential
                    if (MiHomeBridgeClient.isProviderUnavailableError(err)) {
                        historySessions.remove(key, session)
                        onError(IllegalStateException(PROVIDER_BLOCKED_MSG, err))
                        return@resolveEcoCredential
                    }
                    BridgeLog.i("MS3001 Mi Fitness credential unavailable during bind, trying Mi Cloud fallback")
                    try {
                        session.cancelCloud = MiHomeBridgeClient.scaleHistory(
                            context,
                            model,
                            beginTimeMs = 0L,
                            limit = 5,
                            mac = mac,
                            done = {
                                if (cancelled.get() || !session.active) return@scaleHistory
                                historySessions.remove(key, session)
                                onSuccess()
                            },
                            failed = { cloudErr ->
                                if (cancelled.get() || !session.active) return@scaleHistory
                                historySessions.remove(key, session)
                                onError(cloudErr)
                            },
                        )
                    } catch (error: Exception) {
                        cancelled.set(true)
                        historySessions.remove(key, session)
                        onError(error)
                    }
                },
            )
        } catch (error: Exception) {
            cancelled.set(true)
            historySessions.remove(key, session)
            onError(error)
        }
    }

    private fun persistVerifiedToken(context: Context, mac: String, verifiedToken: ByteArray) {
        try {
            val acc = runCatching { OppoAccount.key(context.classLoader) }.getOrNull() ?: return
            val existing = runCatching { HostCredentialCache.getEco(context, acc, mac) }.getOrNull() ?: return
            try {
                runCatching {
                    HostCredentialCache.putEco(
                        context,
                        acc,
                        mac,
                        EcoCredentialResult(
                            token = verifiedToken,
                            userId = existing.userId,
                            isOwner = existing.isOwner,
                            did = existing.did,
                            chipseaLibPath = existing.chipseaLibPath,
                        ),
                    )
                }
            } finally {
                existing.token.fill(0)
                existing.fallbackToken?.fill(0)
            }
        } finally {
            verifiedToken.fill(0)
        }
    }

    @SuppressLint("MissingPermission")
    override fun measure(
        context: Context,
        mac: String,
        profile: UserProfile,
        onLiveWeight: (Double) -> Unit,
        onFinal: (MeasurementRecord) -> Unit,
        onHistory: (MeasurementRecord) -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        val key = norm(mac)
        measureSessions.remove(key)?.stop()
        val session = MeasureSession()
        measureSessions[key] = session

        fun finishError(err: Throwable) {
            if (!session.cancelled.get() && session.delivered.compareAndSet(false, true)) {
                measureSessions.remove(key, session)
                session.stop()
                onError(err)
            }
        }

        fun deliver(record: MeasurementRecord) {
            if (!session.cancelled.get() && session.delivered.compareAndSet(false, true)) {
                lastDeliveredSec[key] = record.timestampEpochSeconds
                measureSessions.remove(key, session)
                session.stop()
                onLiveWeight(record.weightKg)
                onFinal(record)
            }
        }

        val timeoutTask = Runnable {
            finishError(IllegalStateException("等待小米八电极体脂秤测量超时，请确认小米运动健康未占用连接后重上秤"))
        }
        session.timeoutTask = timeoutTask
        session.main.postDelayed(timeoutTask, MEASURE_TIMEOUT_MS)

        var triedFreshBle = false
        var launchCredImpl: ((Boolean) -> Unit)? = null
        fun launchCredentialAndBle(forceRefresh: Boolean) {
            launchCredImpl?.invoke(forceRefresh)
        }

        lateinit var startCloudFallbackImpl: (Throwable?) -> Unit
        fun startCloudFallback(bleFallbackError: Throwable? = null) {
            startCloudFallbackImpl(bleFallbackError)
        }

        fun adoptHandoff(): Boolean {
            val handedOff = synchronized(pendingHandoff) {
                cancelHandoffExpiryLocked(key)
                pendingHandoff.remove(key)
            } ?: return false
            if (!handedOff.connected) {
                handedOff.disconnect()
                return false
            }
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null || !adapter.isEnabled) {
                handedOff.disconnect()
                BridgeLog.i("MS3001 Bluetooth disabled during handoff, falling back to Mi Cloud polling")
                startCloudFallback(IllegalStateException("请开启蓝牙后重新测量"))
                return true
            }
            session.gattSession = handedOff
            session.bleConnected = true
            BridgeLog.i("MS3001 adopted authenticated keep-alive GATT session for live measurement")
            handedOff.rebindForMeasure(
                profile = profile,
                live = { kg ->
                    if (!session.cancelled.get() && !session.delivered.get()) onLiveWeight(kg)
                },
                final = ::deliver,
                onHistory = { record ->
                    if (!session.cancelled.get()) onHistory(record)
                },
                onConnected = { connected -> session.bleConnected = connected },
                failed = { err ->
                    if (session.gattSession === handedOff) session.gattSession = null
                    session.bleConnected = false
                    if (!session.cancelled.get() && !session.delivered.get() && !triedFreshBle) {
                        triedFreshBle = true
                        val authMismatch = isAuthMismatchError(err)
                        if (authMismatch) {
                            BridgeLog.i("MS3001 handed-off BLE key rejected; clearing cache and retrying fresh BLE")
                            runCatching {
                                val account = OppoAccount.key(context.classLoader)
                                HostCredentialCache.remove(context, account, mac)
                            }
                            launchCredentialAndBle(true)
                        } else {
                            BridgeLog.i("MS3001 handed-off BLE session dropped (${err.message}); retrying fresh BLE session")
                            launchCredentialAndBle(false)
                        }
                    } else {
                        BridgeLog.e("MS3001 handed-off BLE session failed", err)
                        finishError(err)
                    }
                },
                closed = {
                    session.bleConnected = false
                    if (session.gattSession === handedOff) session.gattSession = null
                },
                onTokenVerified = { verified -> persistVerifiedToken(context, mac, verified) },
            )
            return true
        }

        startCloudFallbackImpl = cloudImpl@{ bleFallbackError ->
            if (session.cancelled.get() || session.delivered.get()) return@cloudImpl
            try {
                session.cancelCloud = MiHomeBridgeClient.scaleHistory(
                    context,
                    model,
                    beginTimeMs = 0L,
                    limit = 5,
                    mac = mac,
                    done = { initialRecords ->
                        if (session.cancelled.get() || session.delivered.get()) return@scaleHistory
                        val nowSec = System.currentTimeMillis() / 1000L
                        val latest = initialRecords.maxByOrNull { it.timestampEpochSeconds }
                        val prevDelivered = lastDeliveredSec[key] ?: 0L
                        if (latest != null &&
                            nowSec - latest.timestampEpochSeconds <= FRESH_RECORD_WINDOW_SEC &&
                            latest.timestampEpochSeconds > prevDelivered
                        ) {
                            BridgeLog.i("MS3001 using fresh Mi Cloud 8-electrode record for live measurement")
                            deliver(latest)
                            return@scaleHistory
                        }
                        val baselineSec = maxOf(latest?.timestampEpochSeconds ?: 0L, nowSec - RECENT_BASELINE_LOOKBACK_SEC)
                        startCloudPolling(context, mac, baselineSec, session, ::deliver, ::finishError)
                    },
                    failed = { err ->
                        if (session.cancelled.get() || session.delivered.get()) return@scaleHistory
                        if (isTerminalCloudError(err)) {
                            finishError(bleFallbackError ?: toCloudTerminalError(err))
                            return@scaleHistory
                        }
                        BridgeLog.e("MS3001 initial cloud check failed; starting polling", err)
                        val baselineSec = (System.currentTimeMillis() / 1000L) - RECENT_BASELINE_LOOKBACK_SEC
                        startCloudPolling(context, mac, baselineSec, session, ::deliver, ::finishError)
                    },
                )
            } catch (error: Exception) {
                finishError(bleFallbackError ?: error)
            }
        }

        launchCredImpl = launchImpl@{ forceRefresh ->
            if (session.cancelled.get() || session.delivered.get()) return@launchImpl
            try {
                session.cancelCred = resolveEcoCredential(
                    context,
                    mac,
                    forceRefresh = forceRefresh,
                    done = { cred, fromCache ->
                        if (session.cancelled.get() || session.delivered.get()) {
                            cred.token.fill(0)
                            cred.fallbackToken?.fill(0)
                            return@resolveEcoCredential
                        }
                        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                        if (adapter == null || !adapter.isEnabled) {
                            cred.token.fill(0)
                            cred.fallbackToken?.fill(0)
                            BridgeLog.i("MS3001 Bluetooth disabled, falling back to Mi Cloud polling")
                            startCloudFallback(IllegalStateException("请开启蓝牙后重新测量"))
                            return@resolveEcoCredential
                        }
                        try {
                            val btDevice = adapter.getRemoteDevice(norm(mac))
                            lateinit var gattSession: Ms3001GattSession
                            gattSession = Ms3001GattSession(
                                context = context,
                                device = btDevice,
                                credential = cred,
                                profile = profile,
                                live = { kg ->
                                    if (!session.cancelled.get() && !session.delivered.get()) onLiveWeight(kg)
                                },
                                final = ::deliver,
                                onHistory = { record ->
                                    if (!session.cancelled.get()) onHistory(record)
                                },
                                onConnected = { connected -> session.bleConnected = connected },
                                failed = { err ->
                                    if (session.gattSession === gattSession) session.gattSession = null
                                    if (fromCache && isAuthMismatchError(err)) {
                                        BridgeLog.i("MS3001 cached Eco BLE key rejected; refreshing from Mi Fitness")
                                        runCatching {
                                            OppoAccount.key(context.classLoader).let { acc ->
                                                HostCredentialCache.remove(context, acc, mac)
                                            }
                                        }
                                        launchCredentialAndBle(forceRefresh = true)
                                    } else if (isAuthMismatchError(err)) {
                                        BridgeLog.e("MS3001 direct BLE session failed (auth mismatch)", err)
                                        finishError(err)
                                    } else {
                                        BridgeLog.e("MS3001 direct BLE session failed (fromCache=$fromCache); falling back to Mi Cloud polling", err)
                                        startCloudFallback(err)
                                    }
                                },
                                closed = {
                                    session.bleConnected = false
                                    if (session.gattSession === gattSession) session.gattSession = null
                                },
                                onTokenVerified = { verified -> persistVerifiedToken(context, mac, verified) },
                            )
                            session.gattSession = gattSession
                            BridgeLog.i("MS3001 launching direct Eco BLE session (fromCache=$fromCache)")
                            gattSession.connect()
                        } catch (error: Exception) {
                            cred.token.fill(0)
                            cred.fallbackToken?.fill(0)
                            startCloudFallback(error)
                        }
                    },
                    failed = { err ->
                        if (session.cancelled.get() || session.delivered.get()) return@resolveEcoCredential
                        if (MiHomeBridgeClient.isProviderUnavailableError(err)) {
                            finishError(IllegalStateException(PROVIDER_BLOCKED_MSG, err))
                            return@resolveEcoCredential
                        }
                        BridgeLog.e("MS3001 direct BLE credential unavailable, falling back to Mi Cloud polling", err)
                        startCloudFallback()
                    },
                )
            } catch (error: Exception) {
                if (MiHomeBridgeClient.isProviderUnavailableError(error)) {
                    finishError(IllegalStateException(PROVIDER_BLOCKED_MSG, error))
                } else {
                    BridgeLog.e("MS3001 ecoCredential request error; falling back to Mi Cloud polling", error)
                    startCloudFallback()
                }
            }
        }

        if (adoptHandoff()) return
        launchCredentialAndBle(false)
    }

    private fun startCloudPolling(
        context: Context,
        mac: String,
        baselineSec: Long,
        session: MeasureSession,
        deliver: (MeasurementRecord) -> Unit,
        finishError: (Throwable) -> Unit,
    ) {
        if (session.cancelled.get() || session.delivered.get()) return
        val poll = object : Runnable {
            override fun run() {
                if (session.cancelled.get() || session.delivered.get()) return
                try {
                    session.cancelCloud = MiHomeBridgeClient.scaleHistory(
                        context,
                        model,
                        beginTimeMs = baselineSec * 1000L,
                        limit = 5,
                        mac = mac,
                        done = { records ->
                            if (session.cancelled.get() || session.delivered.get()) return@scaleHistory
                            val fresh = pickFreshMeasureRecord(records, baselineSec)
                            if (fresh != null) {
                                BridgeLog.i("MS3001 received synced Mi Cloud 8-electrode record")
                                deliver(fresh)
                            } else {
                                session.main.postDelayed(this, MEASURE_POLL_INTERVAL_MS)
                            }
                        },
                        failed = { err ->
                            if (session.cancelled.get() || session.delivered.get()) return@scaleHistory
                            if (isTerminalCloudError(err)) {
                                finishError(toCloudTerminalError(err))
                                return@scaleHistory
                            }
                            BridgeLog.e("MS3001 cloud poll attempt failed", err)
                            session.main.postDelayed(this, MEASURE_POLL_INTERVAL_MS)
                        },
                    )
                } catch (error: Exception) {
                    finishError(error)
                }
            }
        }
        session.pollTask = poll
        session.main.postDelayed(poll, MEASURE_POLL_INTERVAL_MS)
    }

    override fun receiveHistory(
        context: Context,
        mac: String,
        profile: UserProfile,
        onHistory: (MeasurementRecord) -> Unit,
        onConnected: (Boolean) -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        stopHistory(mac)
        val key = norm(mac)
        val session = HistorySession()
        historySessions[key] = session
        session.connected = true
        onConnected(true)

        val account = runCatching { OppoAccount.key(context.classLoader) }.getOrNull()
        val cachedEco = account?.let { acc ->
            runCatching { HostCredentialCache.getEco(context, acc, mac) }.getOrNull()
        }
        val cachedDid = cachedEco?.did

        // Start passive hardware autoConnect Eco BLE listener so stepping onto the scale while
        // OPPO Health is in the foreground pops up the weighing screen automatically.
        val adapter = runCatching { context.getSystemService(BluetoothManager::class.java)?.adapter }.getOrNull()
        if (cachedEco != null && adapter != null && adapter.isEnabled) {
            try {
                val btDevice = adapter.getRemoteDevice(key)
                lateinit var keepAliveGatt: Ms3001GattSession
                keepAliveGatt = Ms3001GattSession(
                    context = context,
                    device = btDevice,
                    credential = cachedEco,
                    profile = profile,
                    live = { kg ->
                        if (session.active && kg > 0.0) {
                            AutoMeasureLauncher.triggerIfForeground(context, mac, model)
                        }
                    },
                    final = { record ->
                        if (session.active) onHistory(record)
                    },
                    onHistory = { record ->
                        if (session.active) onHistory(record)
                    },
                    onConnected = { connected ->
                        if (session.active) {
                            session.connected = connected
                            onConnected(connected)
                        }
                    },
                    failed = { error ->
                        if (session.gattSession === keepAliveGatt) session.gattSession = null
                        session.active = false
                        session.connected = false
                        session.cancelCloud?.invoke()
                        session.cancelCloud = null
                        historySessions.remove(key, session)
                        BridgeLog.i("MS3001 keep-alive BLE paused: ${error.message}")
                        if (isAuthMismatchError(error)) {
                            runCatching { HostCredentialCache.remove(context, account, mac) }
                        }
                        onConnected(false)
                    },
                    closed = {
                        if (session.gattSession === keepAliveGatt) {
                            session.gattSession = null
                            session.active = false
                            session.connected = false
                            session.cancelCloud?.invoke()
                            session.cancelCloud = null
                            historySessions.remove(key, session)
                            onConnected(false)
                        }
                    },
                    keepAliveMode = true,
                    onTokenVerified = { verified -> persistVerifiedToken(context, mac, verified) },
                )
                session.gattSession = keepAliveGatt
                keepAliveGatt.connect()
                BridgeLog.i("MS3001 started foreground keep-alive autoConnect BLE listener")
            } catch (error: Exception) {
                cachedEco.token.fill(0)
                cachedEco.fallbackToken?.fill(0)
                BridgeLog.e("MS3001 keep-alive BLE start failed", error)
            }
        } else if (cachedEco != null) {
            cachedEco.token.fill(0)
            cachedEco.fallbackToken?.fill(0)
        }

        val now = System.currentTimeMillis()
        val last = lastCloudSyncMs[key] ?: 0L
        if (now - last < CLOUD_SYNC_COOLDOWN_MS) return
        lastCloudSyncMs[key] = now
        val sinceSec = lastImportedSec[key] ?: ((now / 1000L) - DEFAULT_LOOKBACK_SEC).coerceAtLeast(0L)
        try {
            session.cancelCloud = MiHomeBridgeClient.scaleHistory(
                context,
                model,
                beginTimeMs = sinceSec * 1000L,
                limit = 20,
                mac = mac,
                did = cachedDid,
                done = { records ->
                    if (!session.active) return@scaleHistory
                    var newest = lastImportedSec[key] ?: 0L
                    val fresh = records
                        .filter { it.timestampEpochSeconds > newest }
                        .sortedBy { it.timestampEpochSeconds }
                    for (record in fresh) {
                        onHistory(record)
                        if (record.timestampEpochSeconds > newest) newest = record.timestampEpochSeconds
                    }
                    if (newest > 0L) lastImportedSec[key] = newest
                },
                failed = { error ->
                    if (MiHomeBridgeClient.isProviderUnavailableError(error)) {
                        BridgeLog.i("MS3001 background cloud history skipped (provider unavailable)")
                    } else {
                        BridgeLog.e("MS3001 cloud history sync failed", error)
                    }
                },
            )
        } catch (error: Exception) {
            BridgeLog.e("MS3001 cloud history sync error", error)
        }
    }

    override fun disconnect(mac: String) {
        measureSessions.remove(norm(mac))?.stop()
        stopHistory(mac)
        // Intentionally leave pendingHandoff intact because OppoAfuRuntime.stopAll() calls disconnect()
        // right before measure() adopts the handed-off GATT session.
    }

    private fun stopHistory(mac: String) {
        historySessions.remove(norm(mac))?.stop()
    }

    private fun isTerminalCloudError(err: Throwable): Boolean =
        MiHomeBridgeClient.isProviderUnavailableError(err) ||
            (err as? MiHomeFailure)?.code in TERMINAL_CLOUD_ERROR_CODES

    private fun toCloudTerminalError(err: Throwable): Throwable =
        if (MiHomeBridgeClient.isProviderUnavailableError(err)) {
            IllegalStateException(PROVIDER_BLOCKED_MSG, err)
        } else {
            err
        }

    private fun isAuthMismatchError(err: Throwable): Boolean {
        val msg = err.message.orEmpty()
        return msg.contains("设备签名校验失败") || msg.contains("提示未绑定") || msg.contains("AppVerify")
    }

    companion object {
        private const val PROVIDER_BLOCKED_MSG =
            "系统拦截了桥接模块后台启动，请删除并重新添加此体脂秤，或在系统设置中允许 OHealth Connect 关联启动"
        private const val MEASURE_POLL_INTERVAL_MS = 3_000L
        private const val HANDOFF_EXPIRE_MS = 6_000L
        private const val MEASURE_TIMEOUT_MS = 120_000L
        private const val FRESH_RECORD_WINDOW_SEC = 45L
        private const val RECENT_BASELINE_LOOKBACK_SEC = 30L
        private const val CLOUD_SYNC_COOLDOWN_MS = 60_000L
        private const val DEFAULT_LOOKBACK_SEC = 7L * 24L * 3600L
        private val TERMINAL_CLOUD_ERROR_CODES = setOf(
            "NOT_LOGGED_IN",
            "SESSION_EXPIRED",
            "ACCOUNT_CHANGED",
            "DEVICE_REMOVED",
            "NOT_INSTALLED",
            "ROOT_DENIED",
            "CACHE_UNSUPPORTED",
            "USER_LOCKED",
            "KEY_UNAVAILABLE",
            "UNSUPPORTED_MODEL",
        )

        internal fun pickFreshMeasureRecord(records: List<MeasurementRecord>, baselineSec: Long): MeasurementRecord? {
            val fresh = records.filter { it.timestampEpochSeconds > baselineSec }
            return fresh.filter { it.eightElectrode != null }.maxByOrNull { it.timestampEpochSeconds }
                ?: fresh.maxByOrNull { it.timestampEpochSeconds }
        }
    }
}
