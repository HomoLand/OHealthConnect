package io.github.homoland.ohealthscalebridge.hook.oppo

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.homoland.ohealthscalebridge.BridgeLog
import io.github.homoland.ohealthscalebridge.device.DeviceRegistry
import io.github.homoland.ohealthscalebridge.device.xiaomi.XiaomiModels
import io.github.homoland.ohealthscalebridge.hook.XposedApi
import io.github.homoland.ohealthscalebridge.store.BridgeBindingStore
import io.github.homoland.ohealthscalebridge.store.HostCredentialCache
import io.github.homoland.ohealthscalebridge.xiaomi.MiHomeBridgeClient
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 1. Preserves precomputed 8-electrode body composition when claiming unclaimed records
 *    (`WeightScaleServiceImpl.r0` returns `null` without Boohee raw impedance).
 * 2. Syncs recent online cloud history for bound Xiaomi 8-electrode scales when opening
 *    「待认领数据」 (`BodyFatUnclaimedViewModel.v`), so offline measurements can be claimed directly.
 */
internal object BooheeClaimHook {
    private const val SYNC_COOLDOWN_MS = 20_000L
    private const val DEFAULT_LOOKBACK_SEC = 7L * 24L * 3600L
    private val lastSyncAttemptMs = ConcurrentHashMap<String, Long>()
    private val lastSyncedSec = ConcurrentHashMap<String, Long>()

    fun install(cl: ClassLoader) {
        val serviceImpl = XposedApi.findClass(cl, OppoHostContract.WEIGHT_SCALE_SERVICE_IMPL)
        XposedApi.hookAfter(serviceImpl, "r0") { chain, result ->
            if (result != null || chain.args.size != 2) return@hookAfter result
            val item = chain.getArg(0) ?: return@hookAfter null
            val ownerUserTagId = (chain.getArg(1) as? String)?.takeIf { it.isNotBlank() } ?: return@hookAfter null
            val deviceUniqueId = runCatching {
                OppoReflect.readString(item, "getDeviceUniqueId", "deviceUniqueId")
            }.getOrNull()
            val detail = runCatching {
                OppoReflect.readString(item, "getBodyCompositionDetail", "bodyCompositionDetail")
            }.getOrNull()
            val isBoundDevice = !deviceUniqueId.isNullOrBlank() && runCatching {
                val context = OppoReflect.context() ?: return@runCatching false
                val account = OppoAccount.key(cl)
                BridgeBindingStore.contains(context, account, deviceUniqueId)
            }.getOrDefault(false)
            if (!shouldPreservePrecomputedClaim(isBoundDevice, detail)) return@hookAfter null
            OppoReflect.call(item, "setUserTagId", ownerUserTagId)
            BridgeLog.i("BooheeClaimHook preserved precomputed body composition during claim")
            item
        }

        val unclaimedVm = XposedApi.findClass(cl, OppoHostContract.BODY_FAT_UNCLAIMED_VM)
        XposedApi.hookAfter(unclaimedVm, "v") { chain, result ->
            val vm = chain.thisObject ?: return@hookAfter result
            val count = (chain.args.getOrNull(0) as? Number)?.toInt() ?: 40
            val endTime = (chain.args.getOrNull(1) as? Number)?.toLong() ?: 0L
            if (endTime < System.currentTimeMillis() - 60_000L) return@hookAfter result
            val context = OppoReflect.context() ?: return@hookAfter result
            val account = runCatching { OppoAccount.key(cl) }.getOrNull() ?: return@hookAfter result
            OppoReflect.postMain { syncUnclaimedHistory(cl, context, vm, account, count) }
            result
        }

        BridgeLog.i("claim hook installed (6.11.11)")
    }

    private fun syncUnclaimedHistory(
        cl: ClassLoader,
        context: Context,
        vm: Any,
        account: String,
        count: Int,
    ) {
        val now = System.currentTimeMillis()
        val lastAttempt = lastSyncAttemptMs[account] ?: 0L
        if (now - lastAttempt < SYNC_COOLDOWN_MS) return

        val targets = BridgeBindingStore.devices(context, account)
            .filterValues { XiaomiModels.supportsEcoCloudHistory(it) }
            .entries
            .toList()
        if (targets.isEmpty()) return

        lastSyncAttemptMs[account] = now
        val remaining = AtomicInteger(targets.size)
        val importedCount = AtomicInteger(0)

        fun onQuerySettled() {
            if (remaining.decrementAndGet() != 0) return
            val totalImported = importedCount.get()
            if (totalImported <= 0) return
            if (runCatching { OppoAccount.key(cl) == account }.getOrDefault(false).not()) return
            BridgeLog.i("BooheeClaimHook imported $totalImported unclaimed online record(s); refreshing list")
            Handler(Looper.getMainLooper()).postDelayed({
                if (runCatching { OppoAccount.key(cl) == account }.getOrDefault(false)) {
                    runCatching { OppoReflect.call(vm, "v", count, Long.MAX_VALUE) }
                }
            }, 500L)
        }

        for ((mac, model) in targets) {
            val cacheKey = "$account|$mac"
            val sinceSec = lastSyncedSec[cacheKey]
                ?: ((now / 1000L) - DEFAULT_LOOKBACK_SEC).coerceAtLeast(0L)
            val cachedDid = if (model == XiaomiModels.MS3001) {
                runCatching {
                    val eco = HostCredentialCache.getEco(context, account, mac)
                    try { eco?.did } finally { eco?.token?.fill(0) }
                }.getOrNull()
            } else {
                null
            }
            try {
                MiHomeBridgeClient.scaleHistory(
                    context,
                    model,
                    beginTimeMs = sinceSec * 1000L,
                    limit = 20,
                    mac = mac,
                    did = cachedDid,
                    done = { records ->
                        val fresh = records
                            .filter { it.timestampEpochSeconds > sinceSec }
                            .sortedBy { it.timestampEpochSeconds }
                        if (fresh.isNotEmpty()) {
                            runCatching {
                                val managerClass = cl.loadClass(OppoHostContract.BH_DEVICE_MANAGER)
                                val companion = managerClass.getField("Companion").get(null)!!
                                val bhManager = OppoReflect.call(companion, "a")!!
                                val factory = OppoObjectFactory(cl)
                                val body = OppoBodyComposition(cl, factory)
                                body.prepare(bhManager, null)
                                var newest = lastSyncedSec[cacheKey] ?: sinceSec
                                for (rec in fresh) {
                                    body.importHistory(bhManager, mac, rec, deviceModel = model)
                                    if (rec.timestampEpochSeconds > newest) newest = rec.timestampEpochSeconds
                                    importedCount.incrementAndGet()
                                }
                                lastSyncedSec[cacheKey] = newest
                            }.onFailure { err ->
                                BridgeLog.e("BooheeClaimHook failed to import unclaimed cloud record", err)
                            }
                        }
                        onQuerySettled()
                    },
                    failed = { err ->
                        if (MiHomeBridgeClient.isProviderUnavailableError(err)) {
                            BridgeLog.i("BooheeClaimHook online sync skipped (provider unavailable)")
                        } else {
                            BridgeLog.e("BooheeClaimHook online sync failed ($model)", err)
                        }
                        onQuerySettled()
                    },
                )
            } catch (error: Exception) {
                BridgeLog.e("BooheeClaimHook online sync error ($model)", error)
                onQuerySettled()
            }
        }
    }

    internal fun shouldPreservePrecomputedClaim(
        isBoundDevice: Boolean,
        bodyCompositionDetail: String?,
    ): Boolean {
        if (isBoundDevice) return true
        val raw = bodyCompositionDetail?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        val productModel = json.optJSONObject("recalcRaw")
            ?.optJSONObject("deviceModel")
            ?.optString("productModel")
            ?.takeIf { it.isNotBlank() }
        if (productModel != null && DeviceRegistry.byModel(productModel) != null) return true
        return json.optString("weight_source") == "eight_electrode" ||
            raw.contains("\"eight_electrode\"")
    }
}
