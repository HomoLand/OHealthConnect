package io.github.homoland.ohealthconnect.hook.ftms.watch

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.BridgeFormat
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.hook.oppo.OppoHostContract
import io.github.homoland.ohealthconnect.hook.oppo.OppoReflect
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Subscribes to OPPO Watch live HR (`:transport`) and relays it across processes to active FTMS sessions. */
object WatchHrBridge {
    const val ACTION_WATCH_HR = "io.github.homoland.ohealthconnect.ACTION_WATCH_HR"
    const val EXTRA_BPM = "bpm"
    const val EXTRA_TS = "ts"
    const val EXTRA_SOURCE = "source"
    const val EXTRA_SENDER_PID = "sender_pid"
    const val SOURCE_SPORT_CAST = "sport_cast"
    const val SOURCE_PASSIVE_STORE = "passive_store"

    data class WatchHrSample(val bpm: Int, val isLive: Boolean, val timestampMs: Long)

    private const val DETAIL_HEARTRATE_KEY = 3
    private const val SPORT_CAST_TTL_MS = 15_000L
    private const val PASSIVE_STORE_TTL_MS = 300_000L
    private const val LOG_THROTTLE_MS = 60_000L

    private data class HrReading(val bpm: Int, val timestampMs: Long)

    private val sportCastHr = AtomicReference<HrReading?>(null)
    private val passiveStoreHr = AtomicReference<HrReading?>(null)
    private val sessionActive = AtomicBoolean(false)
    private val receiverRegistered = AtomicBoolean(false)
    private val relayEnabled = AtomicBoolean(true)
    private val lastLogMs = AtomicLong(0L)

    fun install(cl: ClassLoader, receive: Boolean = true, relay: Boolean = true) {
        relayEnabled.set(relay)
        if (receive) {
            ensureReceiverRegistered(OppoReflect.context())
            XposedApi.hookAfter(Application::class.java, "onCreate") { chain, res ->
                (chain.thisObject as? Application)?.let(::ensureReceiverRegistered)
                res
            }
        }

        val protoHelper = XposedApi.findClass(cl, OppoHostContract.SCREEN_MIRROR_PROTO_HELPER)
        XposedApi.hookAfter(protoHelper, "q") { _, result ->
            val map = result as? Map<*, *> ?: return@hookAfter result
            val bpm = (map[DETAIL_HEARTRATE_KEY] as? Number)?.toInt()
            if (bpm != null && bpm in BridgeFormat.VALID_HR_RANGE) {
                onSportCastHr(bpm, System.currentTimeMillis())
            }
            result
        }

        val hrStoreClass = XposedApi.findClass(cl, OppoHostContract.HEART_RATE_STORE)
        XposedApi.hookAfter(hrStoreClass, "b") { chain, result ->
            val items = chain.args.firstOrNull() as? List<*> ?: return@hookAfter result
            val nowMs = System.currentTimeMillis()
            var latestBpm: Int? = null
            var latestTs = 0L
            for (item in items) {
                if (item == null) continue
                val bpm = (OppoReflect.read(item, "getHeartRateValue", "heartRateValue") as? Number)?.toInt() ?: continue
                val ts = (OppoReflect.read(item, "getDataCreatedTimestamp", "dataCreatedTimestamp") as? Number)?.toLong() ?: continue
                if (bpm in BridgeFormat.VALID_HR_RANGE && ts in (nowMs - PASSIVE_STORE_TTL_MS)..(nowMs + 5_000L) && ts >= latestTs) {
                    latestTs = ts
                    latestBpm = bpm
                }
            }
            if (latestBpm != null && latestTs > 0L) {
                onPassiveStoreHr(latestBpm, latestTs)
            }
            result
        }

        BridgeLog.i("ftms watch-hr bridge installed")
    }

    fun ensureReceiverRegistered(context: Context?) {
        if (context == null || !receiverRegistered.compareAndSet(false, true)) return
        val appCtx = context.applicationContext ?: context
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != ACTION_WATCH_HR) return
                val senderPid = intent.getIntExtra(EXTRA_SENDER_PID, -1)
                if (senderPid > 0 && senderPid == android.os.Process.myPid()) return
                val bpm = intent.getIntExtra(EXTRA_BPM, -1)
                val ts = intent.getLongExtra(EXTRA_TS, 0L)
                val source = intent.getStringExtra(EXTRA_SOURCE) ?: return
                onRemoteWatchHr(bpm, ts, source)
            }
        }
        runCatching {
            appCtx.registerReceiver(receiver, IntentFilter(ACTION_WATCH_HR), Context.RECEIVER_NOT_EXPORTED)
        }.onFailure {
            receiverRegistered.set(false)
        }
    }

    fun setSessionActive(active: Boolean) {
        if (active) {
            ensureReceiverRegistered(OppoReflect.context())
        }
        sessionActive.set(active)
    }

    fun onRemoteWatchHr(bpm: Int, ts: Long, source: String) {
        if (bpm !in BridgeFormat.VALID_HR_RANGE || ts <= 0L) return
        when (source) {
            SOURCE_SPORT_CAST -> onSportCastHr(bpm, ts, relay = false)
            SOURCE_PASSIVE_STORE -> onPassiveStoreHr(bpm, ts, relay = false)
        }
    }

    fun onSportCastHr(bpm: Int, nowMs: Long = System.currentTimeMillis(), relay: Boolean = relayEnabled.get()) {
        if (bpm !in BridgeFormat.VALID_HR_RANGE) return
        sportCastHr.set(HrReading(bpm, nowMs))
        maybeLogHr(SOURCE_SPORT_CAST, bpm, relay)
        if (relay) relayHr(SOURCE_SPORT_CAST, bpm, nowMs)
        val ageMs = System.currentTimeMillis() - nowMs
        if (sessionActive.get() && ageMs in -5_000L..SPORT_CAST_TTL_MS) {
            BleHrsGattServer.updateHeartRate(bpm, nowMs)
        }
    }

    fun onPassiveStoreHr(bpm: Int, sampleTimeMs: Long, relay: Boolean = relayEnabled.get()) {
        if (bpm !in BridgeFormat.VALID_HR_RANGE) return
        while (true) {
            val existing = passiveStoreHr.get()
            if (existing != null && sampleTimeMs < existing.timestampMs) return
            if (passiveStoreHr.compareAndSet(existing, HrReading(bpm, sampleTimeMs))) break
        }
        maybeLogHr(SOURCE_PASSIVE_STORE, bpm, relay)
        if (relay) relayHr(SOURCE_PASSIVE_STORE, bpm, sampleTimeMs)
    }

    fun latestHrSample(nowMs: Long = System.currentTimeMillis()): WatchHrSample? {
        sportCastHr.get()?.let {
            if (nowMs - it.timestampMs in -5_000L..SPORT_CAST_TTL_MS) {
                return WatchHrSample(it.bpm, isLive = true, timestampMs = it.timestampMs)
            }
        }
        passiveStoreHr.get()?.let {
            if (nowMs - it.timestampMs in -5_000L..PASSIVE_STORE_TTL_MS) {
                return WatchHrSample(it.bpm, isLive = false, timestampMs = it.timestampMs)
            }
        }
        return null
    }

    fun latestHrBpm(nowMs: Long = System.currentTimeMillis()): Int? = latestHrSample(nowMs)?.bpm

    fun resetForTest() {
        sportCastHr.set(null)
        passiveStoreHr.set(null)
        sessionActive.set(false)
        relayEnabled.set(true)
        lastLogMs.set(0L)
    }

    private fun relayHr(source: String, bpm: Int, ts: Long) {
        val ctx = OppoReflect.context() ?: return
        runCatching {
            val intent = Intent(ACTION_WATCH_HR).apply {
                setPackage(BridgeConstants.TARGET_PACKAGE)
                putExtra(EXTRA_BPM, bpm)
                putExtra(EXTRA_TS, ts)
                putExtra(EXTRA_SOURCE, source)
                putExtra(EXTRA_SENDER_PID, android.os.Process.myPid())
            }
            ctx.sendBroadcast(intent)
        }
    }

    private fun maybeLogHr(source: String, bpm: Int, relay: Boolean) {
        val now = System.currentTimeMillis()
        val prev = lastLogMs.get()
        if (prev == 0L || now - prev >= LOG_THROTTLE_MS) {
            if (lastLogMs.compareAndSet(prev, now)) {
                BridgeLog.i("ftms watch-hr src=$source bpm=$bpm relay=$relay")
            }
        }
    }
}
