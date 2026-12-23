package io.github.homoland.ohealthconnect.hook.oppo

import android.content.Context
import android.os.SystemClock
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.DeviceRegistry
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.store.BridgeBindingStore
import java.util.concurrent.ConcurrentHashMap

object BooheeDeviceOverlayHook {
    private const val UNBIND_TOMBSTONE_MS = 60_000L
    private val recentUnbinds = ConcurrentHashMap<Pair<String, String>, Long>()

    private fun unbindKey(account: String, mac: String): Pair<String, String> =
        account to BridgeBindingStore.normalize(mac)

    fun markUnbound(account: String, mac: String, nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        if (account.isBlank() || mac.isBlank()) return
        recentUnbinds[unbindKey(account, mac)] = nowElapsedMs
    }

    fun clearUnbound(account: String, mac: String) {
        if (account.isBlank() || mac.isBlank()) return
        recentUnbinds.remove(unbindKey(account, mac))
    }

    internal fun isRecentlyUnbound(account: String, mac: String, nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean {
        if (account.isBlank() || mac.isBlank()) return false
        val key = unbindKey(account, mac)
        val ts = recentUnbinds[key] ?: return false
        if (nowElapsedMs - ts < UNBIND_TOMBSTONE_MS) return true
        recentUnbinds.remove(key, ts)
        return false
    }

    fun install(cl: ClassLoader) {
        val converter = XposedApi.findClass(cl, OppoHostContract.BOOHEE_DEVICE_CONVERTER)
        XposedApi.hookAfter(converter, "apply") { _, result ->
            val original = result as? List<*> ?: return@hookAfter result
            runCatching {
                val context = OppoReflect.context() ?: return@runCatching result
                val account = runCatching { OppoAccount.key(cl) }.getOrNull() ?: return@runCatching result
                val nonNull = original.filterNotNull()
                val kept = ArrayList<Any>(nonNull.size)
                for (item in nonNull) {
                    val mac = OppoReflect.readString(item, "d", "getMac", "mac")?.takeIf { it.isNotBlank() }
                    if (mac != null && isRecentlyUnbound(account, mac)) continue
                    kept.add(item)
                    val model = OppoReflect.readString(item, "f", "getModel", "model") ?: continue
                    if (mac != null && DeviceRegistry.byModel(model) != null) {
                        BridgeBindingStore.add(context, account, mac, model)
                    }
                }
                val existing = kept
                    .mapNotNull { OppoReflect.readString(it, "d", "getMac", "mac")?.takeIf { m -> m.isNotBlank() } }
                    .map(BridgeBindingStore::normalize)
                    .toSet()
                val factory = OppoObjectFactory(cl)
                for ((mac, model) in BridgeBindingStore.devices(context, account).filterKeys {
                    it !in existing && !isRecentlyUnbound(account, it)
                }) {
                    kept.add(factory.createWeightDevice(mac, DeviceRegistry.byModel(model)?.isConnected(mac) == true, model))
                }
                kept
            }.onFailure { err ->
                BridgeLog.e("device converter overlay failed", err)
            }.getOrDefault(result)
        }

        val tabController = XposedApi.findClass(cl, OppoHostContract.DEVICE_TAB_CONTROLLER)
        XposedApi.hookAll(tabController, "K") { chain ->
            if (chain.args.size != 3) return@hookAll chain.proceed()
            val original = chain.getArg(1) as? List<*> ?: return@hookAll chain.proceed()
            val updated = runCatching {
                val context = OppoReflect.context() ?: return@runCatching original
                val account = runCatching { OppoAccount.key(cl) }.getOrNull() ?: return@runCatching original
                overlayUserDevices(cl, context, account, original)
            }.onFailure { err ->
                BridgeLog.e("device tab overlay failed", err)
            }.getOrDefault(original)
            chain.proceed(arrayOf(chain.getArg(0), updated, chain.getArg(2)))
        }
        BridgeLog.i("device overlay hooks installed (${OppoHostContract.current.profileId})")
    }

    internal fun overlayUserDevices(
        cl: ClassLoader,
        context: Context,
        account: String,
        original: List<*>,
    ): List<Any> {
        val nonNull = original.filterNotNull()
        val kept = ArrayList<Any>(nonNull.size)
        val existing = HashSet<String>()
        for (item in nonNull) {
            val rawMac = OppoReflect.readString(item, "getMac", "mac")?.takeIf { it.isNotBlank() }
            val rawUid = OppoReflect.readString(item, "getDeviceUniqueId", "deviceUniqueId")?.takeIf { it.isNotBlank() }
            if ((rawMac != null && isRecentlyUnbound(account, rawMac)) ||
                (rawUid != null && isRecentlyUnbound(account, rawUid))
            ) {
                continue
            }
            val effectiveId = rawMac ?: rawUid
            kept.add(item)
            rawMac?.let { existing += BridgeBindingStore.normalize(it) }
            rawUid?.let { existing += BridgeBindingStore.normalize(it) }
            val model = OppoReflect.readString(item, "getModel", "model") ?: continue
            if (effectiveId != null && DeviceRegistry.byModel(model) != null) {
                BridgeBindingStore.add(context, account, effectiveId, model)
            }
        }
        val factory = OppoObjectFactory(cl)
        var injected = 0
        for ((mac, model) in BridgeBindingStore.devices(context, account).filterKeys {
            it !in existing && !isRecentlyUnbound(account, it)
        }) {
            kept.add(factory.createUserDeviceInfo(mac, model))
            injected++
        }
        if (injected > 0) BridgeLog.i("device tab overlay injected $injected bridged scale(s)")
        return kept
    }
}
