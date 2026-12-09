package io.github.homoland.ohealthscalebridge.device.xiaomi

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.homoland.ohealthscalebridge.BridgeLog
import io.github.homoland.ohealthscalebridge.device.HistoryDeviceDriver
import io.github.homoland.ohealthscalebridge.device.MeasurementRecord
import io.github.homoland.ohealthscalebridge.device.UserProfile
import io.github.homoland.ohealthscalebridge.hook.oppo.AutoMeasureLauncher
import io.github.homoland.ohealthscalebridge.hook.oppo.OppoAccount
import io.github.homoland.ohealthscalebridge.store.HostCredentialCache
import io.github.homoland.ohealthscalebridge.xiaomi.MiHomeBridgeClient
import java.util.Locale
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
    @Volatile private var activeMeasureCancel: (() -> Unit)? = null

    private fun norm(mac: String) = mac.uppercase(Locale.ROOT)

    override fun hasSession(mac: String): Boolean =
        super<XiaomiBeaconDriver>.hasSession(mac) || historySessions[norm(mac)]?.active == true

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
        cancelActiveMeasure()
        val cancelled = AtomicBoolean(false)
        val delivered = AtomicBoolean(false)
        val main = Handler(Looper.getMainLooper())
        var cancelCloud: (() -> Unit)? = null
        val pendingTimers = mutableListOf<Runnable>()
        activeMeasureCancel = {
            cancelled.set(true)
            pendingTimers.forEach(main::removeCallbacks)
            pendingTimers.clear()
            cancelCloud?.invoke()
            cancelCloud = null
        }

        super.measure(
            context,
            mac,
            profile,
            onLiveWeight,
            { bleRecord ->
                if (cancelled.get() || !delivered.compareAndSet(false, true)) return@measure
                enrichFromCloud(context, bleRecord, main, cancelled, pendingTimers, { cancelCloud = it }, onFinal)
            },
            onHistory,
            { err ->
                cancelActiveMeasure()
                onError(err)
            },
        )
    }

    private fun enrichFromCloud(
        context: Context,
        ble: MeasurementRecord,
        main: Handler,
        cancelled: AtomicBoolean,
        pendingTimers: MutableList<Runnable>,
        setCancel: ((() -> Unit)?) -> Unit,
        onFinal: (MeasurementRecord) -> Unit,
    ) {
        val delays = longArrayOf(1500L, 3500L, 5500L)
        val settled = AtomicBoolean(false)
        fun attempt(idx: Int) {
            if (cancelled.get() || settled.get()) return
            val beginMs = (ble.timestampEpochSeconds - 180L).coerceAtLeast(0L) * 1000L
            try {
                setCancel(
                    MiHomeBridgeClient.scaleHistory(
                        context,
                        model,
                        beginTimeMs = beginMs,
                        limit = 10,
                        done = { records ->
                            if (cancelled.get() || settled.get()) return@scaleHistory
                            val match = findEnrichedMatch(records, ble)
                            if (match != null && settled.compareAndSet(false, true)) {
                                BridgeLog.i("S800 live measurement enriched with Mi Eco Cloud 8-electrode metrics")
                                onFinal(match)
                            } else if (idx + 1 >= delays.size && settled.compareAndSet(false, true)) {
                                BridgeLog.i("S800 live measurement using BLE weight fallback (no cloud 8-electrode match yet)")
                                onFinal(ble)
                            }
                        },
                        failed = { error ->
                            if (cancelled.get() || settled.get()) return@scaleHistory
                            if (idx + 1 >= delays.size && settled.compareAndSet(false, true)) {
                                BridgeLog.e("S800 cloud enrichment unavailable; falling back to BLE weight", error)
                                onFinal(ble)
                            }
                        },
                    ),
                )
            } catch (error: Exception) {
                if (settled.compareAndSet(false, true)) {
                    BridgeLog.e("S800 cloud enrichment launch failed; falling back to BLE weight", error)
                    onFinal(ble)
                }
            }
        }
        for (i in delays.indices) {
            val task = Runnable { attempt(i) }
            pendingTimers += task
            main.postDelayed(task, delays[i])
        }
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
                    failed = { error -> BridgeLog.e("S800 cloud history sync failed", error) },
                )
            } catch (error: Exception) {
                BridgeLog.e("S800 cloud history sync error", error)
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
                    val hasWeight = frame.objects.any { MiBeaconProtocol.s800(it, System.currentTimeMillis() / 1000L) != null }
                    if (hasWeight && session.active) {
                        AutoMeasureLauncher.triggerIfForeground(context, mac, model)
                        session.delayedCloudSync?.let(session.main::removeCallbacks)
                        val r = Runnable { syncCloud(forceCooldownCheck = false) }
                        session.delayedCloudSync = r
                        session.main.postDelayed(r, 5_000L)
                    }
                },
                {
                    // Continuous keep-alive window ended normally; mark passive idle without failing.
                    if (session.active) {
                        session.connected = false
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

        val account = runCatching { OppoAccount.key(context.classLoader) }.getOrNull()
        val cachedKey = account?.let { runCatching { HostCredentialCache.getBeaconKey(context, it, mac, model) }.getOrNull() }
        if (cachedKey != null) {
            BridgeLog.i("S800 keep-alive using locally cached BeaconKey")
            onKeyReady(cachedKey)
            return
        }

        try {
            session.cancelKey = MiHomeBridgeClient.credential(
                context,
                mac,
                model,
                done = { bleKey ->
                    if (account != null) runCatching { HostCredentialCache.putBeaconKey(context, account, mac, model, bleKey) }
                    onKeyReady(bleKey)
                },
                failed = { err ->
                    if (session.active) {
                        stopHistory(mac)
                        onConnected(false)
                        onError(err)
                    }
                },
            )
        } catch (error: Exception) {
            stopHistory(mac)
            onConnected(false)
            onError(error)
        }
    }

    override fun disconnect(mac: String) {
        cancelActiveMeasure()
        super.disconnect(mac)
        stopHistory(mac)
    }

    private fun cancelActiveMeasure() {
        activeMeasureCancel?.invoke()
        activeMeasureCancel = null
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
        private const val DEFAULT_LOOKBACK_SEC = 7L * 24L * 3600L
        private const val HISTORY_SCAN_WINDOW_MS = 10 * 60_000L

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
