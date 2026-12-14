package io.github.homoland.ohealthconnect.xiaomi

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.BuildConfig
import io.github.homoland.ohealthconnect.device.BridgeDevice
import io.github.homoland.ohealthconnect.hook.oppo.OppoAccount
import io.github.homoland.ohealthconnect.store.HostCredentialCache
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Not a data class so generated toString()/copy() cannot leak token/userId/did. */
internal class EcoCredentialResult(
    val token: ByteArray,
    val userId: String,
    val isOwner: Boolean,
    val did: String,
    val chipseaLibPath: String?,
    val fallbackToken: ByteArray? = null,
)

/** Runs inside OPPO. Only the module's provider can read sessions or request root. */
internal object MiHomeBridgeClient {
    private const val SETTINGS_IPC_TIMEOUT_MS = 2_500L
    private val uri = Uri.parse("content://${BuildConfig.APPLICATION_ID}.mihome")
    private val main = Handler(Looper.getMainLooper())
    private val credExecutor = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(4)).apply { allowCoreThreadTimeOut(true) }
    private val cloudExecutor = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(4)).apply { allowCoreThreadTimeOut(true) }
    private val settingsExecutor = ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(2)) { r ->
        Thread(r, "OHB-SettingsIpc").apply { isDaemon = true }
    }
    private fun account(context: Context) = OppoAccount.key(context.classLoader)
    private fun call(context: Context, account: String, method: String, arg: String? = null, model: String? = null): Bundle {
        val result = context.contentResolver.call(uri, method, arg, Bundle().apply { putString("account", account); putString("model", model) }) ?: error("请安装并启用桥接模块")
        result.getString("error")?.let { throw MiHomeFailure(it, result.getString("message") ?: "模块读取失败") }
        return result
    }
    fun scan(context: Context, model: String, onDevice: (BridgeDevice) -> Unit, onTimeout: () -> Unit, onError: (Throwable) -> Unit): () -> Unit {
        val account = account(context)
        val id = java.util.UUID.randomUUID().toString()
        var active = true
        var proof: android.app.PendingIntent? = null
        lateinit var watchdog: Runnable
        lateinit var poll: Runnable
        fun cleanup() { main.removeCallbacks(watchdog); main.removeCallbacks(poll); proof?.cancel() }
        val deadline = android.os.SystemClock.elapsedRealtime() + 120_000L
        fun cancel() { try { if (active) { active = false; call(context, account, "cancel", id) } } finally { cleanup() } }
        fun handleStatus(status: Bundle, reschedulePoll: Boolean): Boolean {
            if (!active) return true
            return when (status.getString("state")) {
                "READY" -> {
                    active = false
                    cleanup()
                    val mac = status.getString("mac")!!
                    val name = status.getString("name")!!
                    val resolvedModel = status.getString("model")!!
                    val ecoToken = status.getByteArray("ecoToken")
                    val ecoFallbackToken = status.getByteArray("ecoFallbackToken")
                    val ecoUserId = status.getString("ecoUserId")?.takeIf { it.isNotEmpty() }
                    val ecoDid = status.getString("ecoDid")?.takeIf { it.isNotEmpty() }
                    if (ecoToken != null && ecoUserId != null && ecoDid != null) {
                        try {
                            runCatching {
                                HostCredentialCache.putEco(
                                    context,
                                    account,
                                    mac,
                                    EcoCredentialResult(
                                        ecoToken,
                                        ecoUserId,
                                        status.getBoolean("ecoIsOwner", true),
                                        ecoDid,
                                        status.getString("ecoChipseaLibPath"),
                                        ecoFallbackToken,
                                    ),
                                )
                            }
                        } finally {
                            ecoToken.fill(0)
                            ecoFallbackToken?.fill(0)
                        }
                    }
                    val beaconKey = status.getByteArray("beaconKey")
                    if (beaconKey != null && beaconKey.size == 16) {
                        try {
                            runCatching { HostCredentialCache.putBeaconKey(context, account, mac, resolvedModel, beaconKey) }
                        } finally {
                            beaconKey.fill(0)
                        }
                    }
                    onDevice(BridgeDevice(mac, name, resolvedModel))
                    true
                }
                "CANCELLED" -> {
                    active = false
                    cleanup()
                    onError(IllegalStateException(status.getString("message")))
                    true
                }
                else -> {
                    if (reschedulePoll) main.postDelayed(poll, 500)
                    false
                }
            }
        }
        watchdog = Runnable { if (active) { try { cancel() } catch (_: Exception) { }; onTimeout() } }
        main.postDelayed(watchdog, 120_000)
        poll = Runnable {
            if (!active) return@Runnable
            try {
                if (account(context) != account) { cancel(); return@Runnable }
                if (android.os.SystemClock.elapsedRealtime() >= deadline) { cancel(); onTimeout(); return@Runnable }
                val status = call(context, account, "status", id)
                handleStatus(status, reschedulePoll = true)
            } catch (error: Exception) { active = false; cleanup(); onError(error) }
        }
        try {
            proof = android.app.PendingIntent.getBroadcast(context, id.hashCode(), Intent("${BuildConfig.APPLICATION_ID}.CALLER_PROOF").setPackage(context.packageName), android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_ONE_SHOT)
            val receiver = object : android.os.ResultReceiver(main) {
                override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                    if (!active) return
                    if (resultCode == 1 && resultData != null) {
                        handleStatus(resultData, reschedulePoll = false)
                        return
                    }
                    try { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); main.removeCallbacks(poll); main.post(poll) }
                    catch (error: Exception) { active = false; cleanup(); onError(IllegalStateException("无法连接模块凭证服务，请重新从米家读取", error)) }
                }
            }
            val launchIntent = Intent().setComponent(ComponentName(BuildConfig.APPLICATION_ID, "${BuildConfig.APPLICATION_ID}.xiaomi.MiHomeAuthorizeActivity"))
                .putExtra("request", id).putExtra("account", account).putExtra("model", model)
                .putExtra("caller", proof).putExtra("ready", receiver).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val options = android.app.ActivityOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
                context.startActivity(launchIntent, options)
            } else {
                context.startActivity(launchIntent)
            }
        } catch (error: Exception) { try { cancel() } catch (_: Exception) { }; onError(IllegalStateException("无法打开模块授权页，请确认桥接模块已安装且启用", error)) }
        return { main.removeCallbacks(poll); try { cancel() } catch (_: Exception) { active = false } }
    }
    fun credential(
        context: Context,
        mac: String,
        model: String,
        done: (ByteArray) -> Unit,
        failed: (Throwable) -> Unit,
    ): () -> Unit = runAsyncIpc(
        context = context,
        executor = credExecutor,
        timeoutMs = 30_000L,
        timeoutMessage = "读取体脂秤凭证超时，请检查模块 root 授权",
        busyMessage = "凭证读取繁忙，请稍后重试",
        onDropResult = { key -> key.fill(0) },
        work = { account ->
            val result = call(context, account, "credential", mac, model)
            check(result.getString("model") == model) { "体脂秤型号与凭证不匹配" }
            result.getByteArray("key") ?: error("体脂秤凭证不可用")
        },
        done = done,
        failed = failed,
    )

    fun ecoCredential(
        context: Context,
        mac: String,
        model: String,
        done: (EcoCredentialResult) -> Unit,
        failed: (Throwable) -> Unit,
    ): () -> Unit = runAsyncIpc(
        context = context,
        executor = credExecutor,
        timeoutMs = 15_000L,
        timeoutMessage = "读取小米运动健康凭证超时",
        busyMessage = "凭证读取繁忙，请稍后重试",
        onDropResult = { eco ->
            eco.token.fill(0)
            eco.fallbackToken?.fill(0)
        },
        work = { account ->
            val result = call(context, account, "eco_credential", mac, model)
            val token = result.getByteArray("token") ?: error("体脂秤凭证不可用")
            val fallbackToken = result.getByteArray("fallbackToken")
            val userId = result.getString("userId")?.takeIf { it.isNotEmpty() } ?: error("体脂秤账号信息不可用")
            val did = result.getString("did")?.takeIf { it.isNotEmpty() } ?: error("体脂秤设备 ID 不可用")
            val isOwner = result.getBoolean("isOwner", true)
            val chipseaLibPath = result.getString("chipseaLibPath")
            EcoCredentialResult(token, userId, isOwner, did, chipseaLibPath, fallbackToken)
        },
        done = done,
        failed = failed,
    )

    fun remove(context: Context, account: String, mac: String) { call(context, account, "remove", mac) }

    fun isProviderUnavailableError(error: Throwable): Boolean {
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is IllegalArgumentException || cur is SecurityException) return true
            val msg = cur.message.orEmpty()
            if (msg.contains("Unknown authority") ||
                msg.contains("请安装并启用桥接模块") ||
                msg.contains("OHealth Connect")
            ) return true
            cur = cur.cause
        }
        return false
    }

    fun scaleHistory(
        context: Context,
        model: String,
        beginTimeMs: Long = 0L,
        limit: Int = 20,
        mac: String? = null,
        did: String? = null,
        done: (List<io.github.homoland.ohealthconnect.device.MeasurementRecord>) -> Unit,
        failed: (Throwable) -> Unit,
    ): () -> Unit = runAsyncIpc(
        context = context,
        executor = cloudExecutor,
        timeoutMs = 20_000L,
        timeoutMessage = "同步小米云端体脂记录超时",
        busyMessage = "米家服务繁忙，请稍后重试",
        onDropResult = {},
        work = { account ->
            val extras = Bundle().apply {
                putString("account", account)
                putString("model", model)
                putLong("beginTimeMs", beginTimeMs)
                putInt("limit", limit)
                if (!mac.isNullOrBlank()) putString("mac", mac)
                if (!did.isNullOrBlank()) putString("did", did)
            }
            val result = context.contentResolver.call(uri, "scale_history", null, extras)
                ?: error("请安装并启用桥接模块")
            result.getString("error")?.let { throw MiHomeFailure(it, result.getString("message") ?: "模块读取失败") }
            EcoScaleCodec.decodeRecords(result.getString("records") ?: "[]")
        },
        done = done,
        failed = failed,
    )

    private inline fun <T> runAsyncIpc(
        context: Context,
        executor: ThreadPoolExecutor,
        timeoutMs: Long,
        timeoutMessage: String,
        busyMessage: String,
        crossinline onDropResult: (T) -> Unit,
        crossinline work: (account: String) -> T,
        crossinline done: (T) -> Unit,
        crossinline failed: (Throwable) -> Unit,
    ): () -> Unit {
        val account = account(context)
        val active = java.util.concurrent.atomic.AtomicBoolean(true)
        val timeout = Runnable {
            if (active.compareAndSet(true, false)) failed(IllegalStateException(timeoutMessage))
        }
        main.postDelayed(timeout, timeoutMs)
        try {
            executor.execute {
                try {
                    val value = work(account)
                    main.post {
                        main.removeCallbacks(timeout)
                        val sameAccount = runCatching { account(context) }.getOrNull() == account
                        if (active.compareAndSet(true, false) && sameAccount) {
                            done(value)
                        } else {
                            onDropResult(value)
                        }
                    }
                } catch (error: Exception) {
                    main.post {
                        main.removeCallbacks(timeout)
                        if (active.compareAndSet(true, false)) failed(error)
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            main.removeCallbacks(timeout)
            active.set(false)
            failed(IllegalStateException(busyMessage))
        }
        return {
            active.set(false)
            main.removeCallbacks(timeout)
        }
    }

    fun syncCompanionHealthConnect(
        context: Context,
        payloadJson: String,
        previouslyBlocked: Boolean = false,
        fromForegroundRequest: Boolean = false,
    ): Bundle {
        val account = runCatching { account(context) }.getOrNull().orEmpty().ifBlank { "default" }
        val extras = Bundle().apply {
            putString("account", account)
            putString("payload", payloadJson)
            putBoolean("previouslyBlocked", previouslyBlocked)
            putBoolean("fromForegroundRequest", fromForegroundRequest)
        }
        val result = context.contentResolver.call(uri, "hc_sync_records", null, extras)
            ?: error("请安装并启用 OHealth Connect 模块")
        result.getString("error")?.let { throw MiHomeFailure(it, result.getString("message") ?: "同步失败") }
        return result
    }

    internal fun resolveBleHrsBroadcastSetting(
        errorCode: String?,
        hasKey: Boolean,
        value: Boolean,
    ): Boolean? = when {
        errorCode != null -> null
        !hasKey -> null
        else -> value
    }

    internal fun parseBleHrsBroadcastEnabledResult(result: Bundle?): Boolean? {
        if (result == null) {
            BridgeLog.i("ftms ble-hrs settings IPC returned null bundle")
            return null
        }
        val errCode = result.getString("error")
        val hasKey = result.containsKey("bleHrsBroadcastEnabled")
        val value = if (errCode == null && hasKey) result.getBoolean("bleHrsBroadcastEnabled") else false
        val resolved = resolveBleHrsBroadcastSetting(errCode, hasKey, value)
        if (resolved == null) {
            when {
                errCode != null -> BridgeLog.i("ftms ble-hrs settings IPC returned error=$errCode")
                !hasKey -> BridgeLog.i("ftms ble-hrs settings IPC missing bleHrsBroadcastEnabled key")
            }
        }
        return resolved
    }

    internal fun runBoundedSettingsCall(
        timeoutMs: Long = SETTINGS_IPC_TIMEOUT_MS,
        call: () -> Boolean?,
    ): Boolean? {
        val future = try {
            settingsExecutor.submit<Boolean?> { call() }
        } catch (err: java.util.concurrent.RejectedExecutionException) {
            BridgeLog.e("ftms ble-hrs settings IPC rejected", err)
            return null
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            future.cancel(true)
            BridgeLog.i("ftms ble-hrs settings IPC timed out after ${timeoutMs}ms; falling back to cache")
            null
        } catch (err: java.util.concurrent.ExecutionException) {
            BridgeLog.e("ftms ble-hrs settings IPC failed", err.cause ?: err)
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            future.cancel(true)
            BridgeLog.i("ftms ble-hrs settings IPC interrupted")
            null
        }
    }

    fun readBleHrsBroadcastEnabled(context: Context): Boolean? = runBoundedSettingsCall {
        val account = runCatching { account(context) }.getOrNull().orEmpty().ifBlank { "default" }
        val extras = Bundle().apply { putString("account", account) }
        val result = context.contentResolver.call(uri, "module_settings", null, extras)
        parseBleHrsBroadcastEnabledResult(result)
    }
}
