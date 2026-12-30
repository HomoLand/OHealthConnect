package io.github.homoland.ohealthconnect.hook.oppo

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.DeviceRegistry
import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.store.BridgeBindingStore
import io.github.homoland.ohealthconnect.store.HostCredentialCache
import io.github.homoland.ohealthconnect.xiaomi.MiHomeBridgeClient
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 1. Preserves precomputed 8-electrode body composition when claiming unclaimed records
 *    (`WeightScaleServiceImpl.u0` returns `null` without Boohee raw impedance).
 * 2. Syncs recent online cloud history for bound Xiaomi 8-electrode scales when opening
 *    「待认领数据」 (`BodyFatUnclaimedViewModel.t`), so offline measurements can be claimed directly.
 */
internal object BooheeClaimHook {
    private const val SYNC_COOLDOWN_MS = 20_000L
    private const val DEFAULT_LOOKBACK_SEC = 7L * 24L * 3600L
    private val lastSyncAttemptMs = ConcurrentHashMap<String, Long>()
    private val lastSyncedSec = ConcurrentHashMap<String, Long>()
    private val pendingClaimHeightByItem: MutableMap<Any, String> =
        Collections.synchronizedMap(WeakHashMap())
    private val pendingImportCompletion = ConcurrentHashMap<String, PendingImportBatch>()
    private val claimImportExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OHB-Scale-ClaimImport").apply { isDaemon = true }
    }

    private class PendingImportBatch(
        val cacheKey: String,
        val account: String,
        val count: Int,
        val vmRef: WeakReference<Any>,
        val expectedTimestamps: MutableSet<Long>,
        var maxInsertedSec: Long = 0L,
        var anyInserted: Boolean = false,
    )

    fun install(cl: ClassLoader) {
        val unclaimedVm = XposedApi.findClass(cl, OppoHostContract.BODY_FAT_UNCLAIMED_VM)
        XposedApi.hookBefore(unclaimedVm, "q") { chain ->
            val item = chain.args.getOrNull(0) ?: return@hookBefore
            val heightMm = (chain.args.getOrNull(2) as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return@hookBefore
            pendingClaimHeightByItem[item] = heightMm
        }

        val serviceImpl = XposedApi.findClass(cl, OppoHostContract.WEIGHT_SCALE_SERVICE_IMPL)
        XposedApi.hookAfter(serviceImpl, OppoHostContract.WEIGHT_SCALE_CLAIM_METHOD) { chain, result ->
            if (result != null || chain.args.size != 2) return@hookAfter result
            val item = chain.getArg(0) ?: return@hookAfter null
            val ownerUserTagId = (chain.getArg(1) as? String)?.takeIf { it.isNotBlank() } ?: return@hookAfter null
            val heightMm = pendingClaimHeightByItem.remove(item)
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
            val weightRaw = runCatching { OppoReflect.readString(item, "getWeight", "weight") }.getOrNull()
            val itemHeight = runCatching { OppoReflect.readString(item, "getHeight", "height") }.getOrNull()
            recomputeClaimBmi(weightRaw, heightMm ?: itemHeight)?.let { newBmi ->
                runCatching { OppoReflect.call(item, "setBmi", newBmi) }
            }
            BridgeLog.i("BooheeClaimHook preserved precomputed body composition during claim")
            item
        }

        XposedApi.hookAfter(unclaimedVm, "t") { chain, result ->
            val vm = chain.thisObject ?: return@hookAfter result
            val count = (chain.args.getOrNull(0) as? Number)?.toInt() ?: 40
            val endTime = (chain.args.getOrNull(1) as? Number)?.toLong() ?: 0L
            if (endTime < System.currentTimeMillis() - 60_000L) return@hookAfter result
            val context = OppoReflect.context() ?: return@hookAfter result
            val account = runCatching { OppoAccount.key(cl) }.getOrNull() ?: return@hookAfter result
            OppoReflect.postMain { syncUnclaimedHistory(cl, context, vm, account, count) }
            result
        }

        val importCallbackClass = XposedApi.findClass(cl, OppoHostContract.BOOHEE_UNCLAIMED_IMPORT_CALLBACK)
        XposedApi.hookAfter(importCallbackClass, "accept") { chain, result ->
            val self = chain.thisObject ?: return@hookAfter result
            val arg = chain.args.firstOrNull() ?: return@hookAfter result
            val mode = (OppoReflect.readField(self, "i") as? Number)?.toInt() ?: 1
            val rawTs = (OppoReflect.readField(self, "k") as? Number)?.toLong() ?: 0L
            val tsSec = normalizeEpochSeconds(rawTs)
            val mac = if (mode == 0) {
                OppoReflect.readFieldString(self, "m")
            } else {
                OppoReflect.readFieldString(self, "j")
            }
            val succeeded = mode == 0 && (runCatching {
                (OppoReflect.read(arg, "getErrorCode") as? Number)?.toInt()
            }.getOrNull() == 0)
            if (!mac.isNullOrBlank() && tsSec > 0L) {
                onImportInsertFinished(cl, mac, tsSec, succeeded)
            }
            result
        }

        BridgeLog.i("claim hook installed (${OppoHostContract.current.profileId})")
    }

    private fun onImportInsertFinished(
        cl: ClassLoader,
        mac: String,
        timestampSec: Long,
        succeeded: Boolean,
    ) {
        val normMac = mac.trim().uppercase(Locale.ROOT)
        val matching = pendingImportCompletion.entries.filter { (key, _) ->
            key.endsWith("|$normMac")
        }
        for ((key, batch) in matching) {
            var shouldRefresh = false
            synchronized(batch) {
                if (!batch.expectedTimestamps.remove(timestampSec)) return@synchronized
                if (succeeded) {
                    batch.anyInserted = true
                    if (timestampSec > batch.maxInsertedSec) {
                        batch.maxInsertedSec = timestampSec
                    }
                    lastSyncedSec.merge(batch.cacheKey, timestampSec, ::maxOf)
                }
                if (batch.expectedTimestamps.isEmpty()) {
                    pendingImportCompletion.remove(key, batch)
                    shouldRefresh = batch.anyInserted
                }
            }
            if (shouldRefresh && runCatching { OppoAccount.key(cl) == batch.account }.getOrDefault(false)) {
                Handler(Looper.getMainLooper()).post {
                    val targetVm = batch.vmRef.get() ?: return@post
                    if (runCatching { OppoAccount.key(cl) == batch.account }.getOrDefault(false)) {
                        runCatching { OppoReflect.call(targetVm, "t", batch.count, Long.MAX_VALUE) }
                    }
                }
            }
        }
    }

    private fun syncUnclaimedHistory(
        cl: ClassLoader,
        context: Context,
        vm: Any,
        account: String,
        count: Int,
    ) {
        if (OppoAfuRuntime.hasActiveForegroundFlow() ||
            AutoMeasureLauncher.isScaleFlowScreenVisible() ||
            AutoMeasureLauncher.isFtmsFlowActive()
        ) {
            return
        }
        val now = System.currentTimeMillis()
        val lastAttempt = lastSyncAttemptMs[account] ?: 0L
        if (now - lastAttempt < SYNC_COOLDOWN_MS) return

        val targets = BridgeBindingStore.devices(context, account)
            .filterValues { XiaomiModels.supportsEcoCloudHistory(it) }
            .entries
            .toList()
        if (targets.isEmpty()) return

        lastSyncAttemptMs[account] = now
        val vmRef = WeakReference(vm)
        val remaining = AtomicInteger(targets.size)
        val importedCount = AtomicInteger(0)
        val submittedBatches = Collections.synchronizedList(mutableListOf<Pair<String, PendingImportBatch>>())

        fun onQuerySettled() {
            if (remaining.decrementAndGet() != 0) return
            val totalImported = importedCount.get()
            if (totalImported <= 0) return
            if (runCatching { OppoAccount.key(cl) == account }.getOrDefault(false).not()) return
            BridgeLog.i("BooheeClaimHook queued $totalImported unclaimed online record(s) for DB insert")
            // Fallback refresh in case host deduplication skipped h0.d callback for all items.
            Handler(Looper.getMainLooper()).postDelayed({
                var hadPending = false
                val snapshot = synchronized(submittedBatches) { submittedBatches.toList() }
                for ((key, batch) in snapshot) {
                    if (pendingImportCompletion.remove(key, batch)) {
                        hadPending = true
                    }
                }
                if (hadPending) {
                    val targetVm = vmRef.get() ?: return@postDelayed
                    if (runCatching { OppoAccount.key(cl) == account }.getOrDefault(false)) {
                        runCatching { OppoReflect.call(targetVm, "t", count, Long.MAX_VALUE) }
                    }
                }
            }, 3_000L)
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
                            if (OppoAfuRuntime.hasActiveForegroundFlow() ||
                                AutoMeasureLauncher.isScaleFlowScreenVisible() ||
                                AutoMeasureLauncher.isFtmsFlowActive()
                            ) {
                                onQuerySettled()
                                return@scaleHistory
                            }
                            val bhManager = runCatching { OppoAfuRuntime.resolveBhDeviceManager(cl) }.getOrNull()
                            if (bhManager == null) {
                                BridgeLog.e(
                                    "BooheeClaimHook failed to import unclaimed cloud record",
                                    IllegalStateException("Boohee device manager missing"),
                                )
                                onQuerySettled()
                                return@scaleHistory
                            }
                            val factory = OppoObjectFactory(cl)
                            val body = OppoBodyComposition(cl, factory)
                            body.prepareAsync(bhManager, null, forceRefreshProfile = false) { result ->
                                var offloaded = false
                                try {
                                    if (OppoAfuRuntime.hasActiveForegroundFlow() ||
                                        AutoMeasureLauncher.isScaleFlowScreenVisible() ||
                                        AutoMeasureLauncher.isFtmsFlowActive()
                                    ) {
                                        return@prepareAsync
                                    }
                                    if (!runCatching { OppoAccount.key(cl) == account }.getOrDefault(false)) {
                                        return@prepareAsync
                                    }
                                    if (result.isFailure && !body.hasHydratedUserProfile(bhManager)) {
                                        BridgeLog.e("BooheeClaimHook async prepare failed", result.exceptionOrNull())
                                        return@prepareAsync
                                    }
                                    if (result.isFailure) {
                                        BridgeLog.i("BooheeClaimHook async prepare failed (${result.exceptionOrNull()?.message}); continuing with hydrated profile")
                                    }
                                    val normMac = mac.trim().uppercase(Locale.ROOT)
                                    val batchKey = "$account|$normMac"
                                    val batch = PendingImportBatch(
                                        cacheKey = cacheKey,
                                        account = account,
                                        count = count,
                                        vmRef = vmRef,
                                        expectedTimestamps = fresh.mapTo(HashSet()) { it.timestampEpochSeconds },
                                    )
                                    try {
                                        claimImportExecutor.execute {
                                            val submittedTimestamps = HashSet<Long>()
                                            try {
                                                if (OppoAfuRuntime.hasActiveForegroundFlow() ||
                                                    AutoMeasureLauncher.isScaleFlowScreenVisible() ||
                                                    AutoMeasureLauncher.isFtmsFlowActive() ||
                                                    !runCatching { OppoAccount.key(cl) == account }.getOrDefault(false)
                                                ) {
                                                    return@execute
                                                }
                                                synchronized(batch) {
                                                    pendingImportCompletion[batchKey] = batch
                                                }
                                                submittedBatches.add(batchKey to batch)
                                                for (rec in fresh) {
                                                    if (OppoAfuRuntime.hasActiveForegroundFlow() ||
                                                        AutoMeasureLauncher.isScaleFlowScreenVisible() ||
                                                        AutoMeasureLauncher.isFtmsFlowActive() ||
                                                        !runCatching { OppoAccount.key(cl) == account }.getOrDefault(false)
                                                    ) {
                                                        break
                                                    }
                                                    body.importHistory(bhManager, mac, rec, deviceModel = model)
                                                    submittedTimestamps.add(rec.timestampEpochSeconds)
                                                    importedCount.incrementAndGet()
                                                }
                                            } catch (err: Exception) {
                                                BridgeLog.e("BooheeClaimHook failed to import unclaimed cloud record", err)
                                            } finally {
                                                var refreshNow = false
                                                val removeBatch = synchronized(batch) {
                                                    batch.expectedTimestamps.retainAll(submittedTimestamps)
                                                    if (submittedTimestamps.isEmpty() || batch.expectedTimestamps.isEmpty()) {
                                                        refreshNow = batch.anyInserted
                                                        true
                                                    } else {
                                                        false
                                                    }
                                                }
                                                if (removeBatch) {
                                                    val removed = pendingImportCompletion.remove(batchKey, batch)
                                                    if (removed && refreshNow && runCatching { OppoAccount.key(cl) == batch.account }.getOrDefault(false)) {
                                                        Handler(Looper.getMainLooper()).post {
                                                            val targetVm = batch.vmRef.get() ?: return@post
                                                            if (runCatching { OppoAccount.key(cl) == batch.account }.getOrDefault(false)) {
                                                                runCatching { OppoReflect.call(targetVm, "t", batch.count, Long.MAX_VALUE) }
                                                            }
                                                        }
                                                    }
                                                }
                                                onQuerySettled()
                                            }
                                        }
                                        offloaded = true
                                    } catch (err: RejectedExecutionException) {
                                        BridgeLog.e("BooheeClaimHook claim import executor rejected task", err)
                                    }
                                } finally {
                                    if (!offloaded) {
                                        onQuerySettled()
                                    }
                                }
                            }
                            return@scaleHistory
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

    internal fun normalizeEpochSeconds(rawTs: Long): Long =
        if (rawTs >= 10_000_000_000L) rawTs / 1000L else rawTs

    internal fun recomputeClaimBmi(weightRaw: String?, heightRaw: String?): String? {
        val weightGrams = weightRaw?.trim()?.toDoubleOrNull() ?: return null
        val heightVal = heightRaw?.trim()?.toDoubleOrNull() ?: return null
        if (weightGrams <= 0.0 || heightVal <= 0.0) return null
        val weightKg = if (weightGrams > 500.0) weightGrams / 1000.0 else weightGrams
        val heightM = if (heightVal > 300.0) heightVal / 1000.0 else heightVal / 100.0
        if (heightM <= 0.3 || heightM > 3.0) return null
        val bmi = weightKg / (heightM * heightM)
        if (!bmi.isFinite() || bmi <= 0.0) return null
        return DecimalFormat("0.00", DecimalFormatSymbols(Locale.US)).format(bmi)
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
