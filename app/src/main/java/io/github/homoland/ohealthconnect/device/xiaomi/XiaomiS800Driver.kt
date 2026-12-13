package io.github.homoland.ohealthconnect.device.xiaomi

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.homoland.ohealthconnect.BridgeFormat
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.HistoryDeviceDriver
import io.github.homoland.ohealthconnect.device.MeasurementRecord
import io.github.homoland.ohealthconnect.device.UserProfile
import io.github.homoland.ohealthconnect.hook.oppo.AutoMeasureLauncher
import io.github.homoland.ohealthconnect.hook.oppo.OppoAccount
import io.github.homoland.ohealthconnect.xiaomi.MiHomeBridgeClient
import io.github.homoland.ohealthconnect.xiaomi.MiHomeFailure
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

internal class XiaomiS800Driver : XiaomiBeaconDriver(XiaomiModels.S800), HistoryDeviceDriver {
    private class HistorySession {
        @Volatile var active = true
        @Volatile var connected = false
        var cancelKey: (() -> Unit)? = null
        var cancelScan: (() -> Unit)? = null
        var cancelCloud: (() -> Unit)? = null
        var key: ByteArray? = null
        val main = Handler(Looper.getMainLooper())
        var delayedCloudSync: Runnable? = null
    }

    private val historySessions = ConcurrentHashMap<String, HistorySession>()
    private val lastCloudSyncMs = ConcurrentHashMap<String, Long>()
    private val lastImportedSec = ConcurrentHashMap<String, Long>()
    private val activeMeasureCancels = ConcurrentHashMap<String, () -> Unit>()
    private val miHomeUnavailableUntilMs = ConcurrentHashMap<String, Long>()

    private fun norm(mac: String) = BridgeFormat.normalizeMacKey(mac)

    private fun accountKey(context: Context): String =
        runCatching { OppoAccount.key(context.classLoader) }.getOrNull().orEmpty().ifBlank { "default" }

    private fun isMiHomeCloudUnavailable(context: Context): Boolean {
        val until = miHomeUnavailableUntilMs[accountKey(context)] ?: return false
        if (SystemClock.elapsedRealtime() >= until) {
            miHomeUnavailableUntilMs.remove(accountKey(context), until)
            return false
        }
        return true
    }

    private fun markMiHomeCloudUnavailable(context: Context) {
        miHomeUnavailableUntilMs[accountKey(context)] = SystemClock.elapsedRealtime() + NO_IDENTITY_SUPPRESS_MS
    }

    override fun verifyForBind(context: Context, mac: String, onSuccess: () -> Unit, onError: (Throwable) -> Unit) {
        miHomeUnavailableUntilMs.remove(accountKey(context))
        super.verifyForBind(context, mac, onSuccess, onError)
    }

    override fun hasSession(mac: String): Boolean {
        val key = norm(mac)
        return super<XiaomiBeaconDriver>.hasSession(mac) ||
            historySessions[key]?.active == true ||
            activeMeasureCancels.containsKey(key)
    }

    override fun isConnected(mac: String): Boolean =
        super<XiaomiBeaconDriver>.isConnected(mac) || historySessions[norm(mac)]?.connected == true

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
        cancelActiveMeasure(key)
        stopHistory(mac)
        val cancelled = AtomicBoolean(false)
        val delivered = AtomicBoolean(false)
        val main = Handler(Looper.getMainLooper())
        var cancelCloud: (() -> Unit)? = null
        val pendingTimers = mutableListOf<Runnable>()
        lateinit var cancelToken: () -> Unit
        cancelToken = {
            cancelled.set(true)
            pendingTimers.forEach(main::removeCallbacks)
            pendingTimers.clear()
            cancelCloud?.invoke()
            cancelCloud = null
        }
        activeMeasureCancels[key] = cancelToken

        try {
            super.measure(
                context,
                mac,
                profile,
                onLiveWeight,
                { bleRecord ->
                    if (cancelled.get() || !delivered.compareAndSet(false, true)) return@measure
                    enrichFromCloud(context, mac, bleRecord, main, cancelled, pendingTimers, { cancelCloud = it }) { finalRecord ->
                        activeMeasureCancels.remove(key, cancelToken)
                        onFinal(finalRecord)
                    }
                },
                onHistory,
                { err ->
                    activeMeasureCancels.remove(key, cancelToken)
                    cancelToken()
                    onError(err)
                },
            )
        } catch (err: Exception) {
            activeMeasureCancels.remove(key, cancelToken)
            cancelToken()
            throw err
        }
    }

    private fun enrichFromCloud(
        context: Context,
        mac: String,
        ble: MeasurementRecord,
        main: Handler,
        cancelled: AtomicBoolean,
        pendingTimers: MutableList<Runnable>,
        setCancel: ((() -> Unit)?) -> Unit,
        onFinal: (MeasurementRecord) -> Unit,
    ) {
        if (isMiHomeCloudUnavailable(context)) {
            BridgeLog.i("S800 cloud enrichment skipped (no Mi Home identity); using BLE weight")
            onFinal(ble)
            return
        }
        val delays = longArrayOf(2000L, 2500L, 3000L, 3500L)
        val settled = AtomicBoolean(false)
        fun attempt(idx: Int) {
            if (cancelled.get() || settled.get()) return
            val beginMs = (ble.timestampEpochSeconds - 180L).coerceAtLeast(0L) * 1000L
            fun scheduleNextOrFallback(err: Throwable?) {
                if (cancelled.get() || settled.get()) return
                if (err != null && isTerminalCloudError(err)) {
                    if (isNoIdentityCloudError(err)) {
                        markMiHomeCloudUnavailable(context)
                    }
                    if (settled.compareAndSet(false, true)) {
                        if (isNoIdentityCloudError(err) || MiHomeBridgeClient.isProviderUnavailableError(err)) {
                            BridgeLog.i("S800 cloud enrichment skipped (${err.javaClass.simpleName}); falling back to BLE weight")
                        } else {
                            BridgeLog.e("S800 cloud enrichment unavailable (terminal); falling back to BLE weight", err)
                        }
                        onFinal(ble)
                    }
                    return
                }
                val nextIdx = idx + 1
                if (nextIdx < delays.size) {
                    val task = Runnable { attempt(nextIdx) }
                    pendingTimers += task
                    main.postDelayed(task, delays[nextIdx])
                } else if (settled.compareAndSet(false, true)) {
                    if (err != null) {
                        BridgeLog.e("S800 cloud enrichment unavailable; falling back to BLE weight", err)
                    } else {
                        BridgeLog.i("S800 live measurement using BLE weight fallback (no cloud 8-electrode match yet)")
                    }
                    onFinal(ble)
                }
            }
            try {
                setCancel(
                    MiHomeBridgeClient.scaleHistory(
                        context,
                        model,
                        beginTimeMs = beginMs,
                        limit = 10,
                        mac = mac,
                        done = { records ->
                            if (cancelled.get() || settled.get()) return@scaleHistory
                            val match = findEnrichedMatch(records, ble)
                            if (match != null && settled.compareAndSet(false, true)) {
                                BridgeLog.i("S800 live measurement enriched with Mi Eco Cloud 8-electrode metrics")
                                onFinal(match)
                            } else {
                                scheduleNextOrFallback(null)
                            }
                        },
                        failed = { error ->
                            scheduleNextOrFallback(error)
                        },
                    ),
                )
            } catch (error: Exception) {
                scheduleNextOrFallback(error)
            }
        }
        val firstTask = Runnable { attempt(0) }
        pendingTimers += firstTask
        main.postDelayed(firstTask, delays[0])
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
        val keyMac = norm(mac)
        val session = HistorySession()
        historySessions[keyMac] = session

        fun syncCloud(forceCooldownCheck: Boolean) {
            if (!session.active) return
            if (isMiHomeCloudUnavailable(context)) return
            val now = System.currentTimeMillis()
            val last = lastCloudSyncMs[keyMac] ?: 0L
            if (forceCooldownCheck && now - last < CLOUD_SYNC_COOLDOWN_MS) return
            lastCloudSyncMs[keyMac] = now
            val sinceSec = lastImportedSec[keyMac] ?: ((now / 1000L) - DEFAULT_LOOKBACK_SEC).coerceAtLeast(0L)
            try {
                session.cancelCloud?.invoke()
                session.cancelCloud = MiHomeBridgeClient.scaleHistory(
                    context,
                    model,
                    beginTimeMs = sinceSec * 1000L,
                    limit = 20,
                    mac = mac,
                    done = { records ->
                        if (!session.active) return@scaleHistory
                        var newest = lastImportedSec[keyMac] ?: 0L
                        val fresh = records
                            .filter { it.timestampEpochSeconds > newest }
                            .sortedBy { it.timestampEpochSeconds }
                        for (record in fresh) {
                            onHistory(record)
                            if (record.timestampEpochSeconds > newest) newest = record.timestampEpochSeconds
                        }
                        if (newest > 0L) lastImportedSec[keyMac] = newest
                    },
                    failed = { error ->
                        if (isNoIdentityCloudError(error)) {
                            markMiHomeCloudUnavailable(context)
                            BridgeLog.i("S800 background cloud history skipped (no Mi Home identity)")
                        } else if (MiHomeBridgeClient.isProviderUnavailableError(error)) {
                            BridgeLog.i("S800 background cloud history skipped (provider unavailable)")
                        } else {
                            BridgeLog.e("S800 cloud history sync failed", error)
                        }
                    },
                )
            } catch (error: Exception) {
                if (MiHomeBridgeClient.isProviderUnavailableError(error)) {
                    BridgeLog.i("S800 background cloud history skipped (provider unavailable)")
                } else {
                    BridgeLog.e("S800 cloud history sync error", error)
                }
            }
        }

        fun onKeyReady(bleKey: ByteArray) {
            if (!session.active) {
                bleKey.fill(0)
                return
            }
            session.key = bleKey
            val seen = linkedSetOf<Long>()
            val cancel = XiaomiBleScan().start(
                context,
                XiaomiBleScan.MIBEACON,
                mac,
                HISTORY_SCAN_WINDOW_MS,
                { _, data ->
                    val frame = MiBeaconProtocol.decode(data, mac, bleKey, model) ?: return@start
                    if (!seen.add(frame.counter)) return@start
                    if (seen.size > 64) seen.remove(seen.first())
                    val epoch = System.currentTimeMillis() / 1000L
                    val weightRec = frame.objects.firstNotNullOfOrNull { MiBeaconProtocol.s800(it, epoch) }
                    if (weightRec != null && session.active) {
                        recordPendingSingleHandoff(mac, weightRec)
                        AutoMeasureLauncher.triggerIfForeground(context, mac, model)
                        session.delayedCloudSync?.let(session.main::removeCallbacks)
                        val r = Runnable { syncCloud(forceCooldownCheck = false) }
                        session.delayedCloudSync = r
                        session.main.postDelayed(r, 5_000L)
                    }
                },
                {
                    // Continuous keep-alive window ended normally; clean up so ensureForegroundKeepAlive can restart.
                    if (session.active) {
                        stopHistory(mac)
                        onConnected(false)
                    }
                },
                { err ->
                    if (session.active) {
                        stopHistory(mac)
                        onConnected(false)
                        onError(err)
                    }
                },
            )
            session.cancelScan = cancel
            session.connected = session.active
            if (session.active) {
                onConnected(true)
                syncCloud(forceCooldownCheck = true)
            } else {
                cancel()
            }
        }

        session.cancelKey = resolveBeaconKeyWithCache(
            context = context,
            mac = mac,
            allowCacheRead = true,
            allowFallbackOnError = false,
            logTag = "S800 keep-alive using locally cached BeaconKey",
            onKeyReady = ::onKeyReady,
            onError = { error ->
                if (session.active) {
                    stopHistory(mac)
                    onConnected(false)
                    onError(error)
                }
            },
        )
    }

    override fun disconnect(mac: String) {
        cancelActiveMeasure(mac)
        super.disconnect(mac)
        stopHistory(mac)
    }

    private fun cancelActiveMeasure(mac: String) {
        activeMeasureCancels.remove(norm(mac))?.invoke()
    }

    private fun stopHistory(mac: String) {
        val session = historySessions.remove(norm(mac)) ?: return
        session.active = false
        session.connected = false
        session.delayedCloudSync?.let(session.main::removeCallbacks)
        session.delayedCloudSync = null
        session.cancelKey?.invoke()
        session.cancelScan?.invoke()
        session.cancelCloud?.invoke()
        session.key?.fill(0)
        session.key = null
    }

    companion object {
        private const val CLOUD_SYNC_COOLDOWN_MS = 60_000L
        private const val NO_IDENTITY_SUPPRESS_MS = 5 * 60_000L
        private const val DEFAULT_LOOKBACK_SEC = 7L * 24L * 3600L
        private const val HISTORY_SCAN_WINDOW_MS = 10 * 60_000L
        private val NO_IDENTITY_CLOUD_CODES = setOf("NOT_INSTALLED", "NOT_LOGGED_IN")
        private val TERMINAL_CLOUD_CODES = setOf(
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

        private fun isNoIdentityCloudError(err: Throwable): Boolean =
            (err as? MiHomeFailure)?.code in NO_IDENTITY_CLOUD_CODES

        private fun isTerminalCloudError(err: Throwable): Boolean =
            MiHomeBridgeClient.isProviderUnavailableError(err) ||
                (err as? MiHomeFailure)?.code in TERMINAL_CLOUD_CODES

        internal fun findEnrichedMatch(records: List<MeasurementRecord>, ble: MeasurementRecord): MeasurementRecord? =
            records
                .filter { it.eightElectrode != null }
                .filter {
                    abs(it.timestampEpochSeconds - ble.timestampEpochSeconds) <= 120L &&
                        abs(it.weightKg - ble.weightKg) <= 0.15
                }
                .maxByOrNull { it.timestampEpochSeconds }
    }
}
