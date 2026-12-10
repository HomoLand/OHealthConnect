package io.github.homoland.ohealthconnect.hook.ftms.watch

import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.hook.oppo.OppoHostContract
import io.github.homoland.ohealthconnect.hook.oppo.OppoReflect
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Subscribes to OPPO Watch live HR (sports cast & HeartRateStore) and feeds active FTMS workouts. */
object WatchHrBridge {
    private const val DETAIL_HEARTRATE_KEY = 3
    private const val SPORT_CAST_TTL_MS = 15_000L
    private const val PASSIVE_STORE_TTL_MS = 60_000L

    private data class HrReading(val bpm: Int, val timestampMs: Long)

    private val sportCastHr = AtomicReference<HrReading?>(null)
    private val passiveStoreHr = AtomicReference<HrReading?>(null)
    private val sessionActive = AtomicBoolean(false)

    fun install(cl: ClassLoader) {
        val protoHelper = XposedApi.findClass(cl, OppoHostContract.SCREEN_MIRROR_PROTO_HELPER)
        XposedApi.hookAfter(protoHelper, "q") { _, result ->
            val map = result as? Map<*, *> ?: return@hookAfter result
            val bpm = (map[DETAIL_HEARTRATE_KEY] as? Number)?.toInt()
            if (bpm != null && bpm in 35..230) {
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
                if (bpm in 35..230 && ts in (nowMs - PASSIVE_STORE_TTL_MS)..(nowMs + 5_000L) && ts >= latestTs) {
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

    fun setSessionActive(active: Boolean) {
        sessionActive.set(active)
    }

    fun onSportCastHr(bpm: Int, nowMs: Long = System.currentTimeMillis()) {
        if (bpm !in 35..230) return
        sportCastHr.set(HrReading(bpm, nowMs))
        if (sessionActive.get()) {
            BleHrsGattServer.updateHeartRate(bpm)
        }
    }

    fun onPassiveStoreHr(bpm: Int, sampleTimeMs: Long) {
        if (bpm !in 35..230) return
        val existing = passiveStoreHr.get()
        if (existing == null || sampleTimeMs >= existing.timestampMs) {
            passiveStoreHr.set(HrReading(bpm, sampleTimeMs))
        }
        if (sessionActive.get() && sportCastHr.get()?.let { System.currentTimeMillis() - it.timestampMs <= SPORT_CAST_TTL_MS } != true) {
            BleHrsGattServer.updateHeartRate(bpm)
        }
    }

    fun latestHrBpm(nowMs: Long = System.currentTimeMillis()): Int? {
        sportCastHr.get()?.let {
            if (nowMs - it.timestampMs in -5_000L..SPORT_CAST_TTL_MS) return it.bpm
        }
        passiveStoreHr.get()?.let {
            if (nowMs - it.timestampMs in -5_000L..PASSIVE_STORE_TTL_MS) return it.bpm
        }
        return null
    }
}
