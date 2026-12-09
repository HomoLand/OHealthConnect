package io.github.homoland.ohealthscalebridge.hook.oppo

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.homoland.ohealthscalebridge.BridgeConstants
import io.github.homoland.ohealthscalebridge.BridgeLog
import io.github.homoland.ohealthscalebridge.device.DeviceRegistry
import io.github.homoland.ohealthscalebridge.device.xiaomi.XiaomiMs3001Driver
import io.github.homoland.ohealthscalebridge.hook.XposedApi
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Automatically opens OPPO Health's weighing screen when a bridged scale detects a live step-on
 * while OPPO Health is already in the foreground (avoids background-start / overlay restrictions).
 */
internal object AutoMeasureLauncher {
    private const val AUTO_LAUNCH_COOLDOWN_MS = 10_000L
    private const val MEASURE_CLOSED_COOLDOWN_MS = 5_000L
    private const val KEEP_ALIVE_RESUME_DEBOUNCE_MS = 250L
    private const val KEEP_ALIVE_BG_STOP_DELAY_MS = 2_000L
    private const val SKIP_LOG_THROTTLE_MS = 3_000L
    private const val WEIGHT_ACTIVITY = OppoHostContract.BODY_FAT_MEASURE_ACTIVITY
    private const val BIND_ACTIVITY = "com.heytap.device.ui.weight.BodyFatScaleBindActivity"

    private val installed = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var hostClassLoader: ClassLoader? = null
    @Volatile private var resumedActivity: WeakReference<Activity>? = null
    @Volatile private var measureVisible = false
    @Volatile private var bindVisible = false
    @Volatile private var lastMeasureClosedAtMs = 0L
    @Volatile private var lastAutoLaunchAtMs = 0L
    @Volatile private var lastSkipLogAtMs = 0L
    private var pendingKeepAliveTask: Runnable? = null
    private var pendingBgStopTask: Runnable? = null

    fun install(cl: ClassLoader) {
        hostClassLoader = cl
        if (!installed.compareAndSet(false, true)) return
        XposedApi.hookAfter(Activity::class.java, "onResume") { chain, _ ->
            val activity = chain.thisObject as? Activity ?: return@hookAfter Unit
            if (activity.packageName != BridgeConstants.TARGET_PACKAGE) return@hookAfter Unit
            runCatching { onHostActivityResumed(activity, cl) }
                .onFailure { BridgeLog.e("AutoMeasureLauncher onResume failed", it) }
            Unit
        }
        XposedApi.hookBefore(Activity::class.java, "onPause") { chain ->
            val activity = chain.thisObject as? Activity ?: return@hookBefore
            if (activity.packageName != BridgeConstants.TARGET_PACKAGE) return@hookBefore
            runCatching { onHostActivityPaused(activity) }
                .onFailure { BridgeLog.e("AutoMeasureLauncher onPause failed", it) }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun ensureRegistered(context: Context) = Unit

    fun isAppInForeground(): Boolean =
        resumedActivity?.get()?.let { !it.isFinishing && !it.isDestroyed } == true

    private fun onHostActivityResumed(activity: Activity, fallbackCl: ClassLoader) {
        resumedActivity = WeakReference(activity)
        pendingBgStopTask?.let(main::removeCallbacks)
        pendingBgStopTask = null

        when (activity.javaClass.name) {
            WEIGHT_ACTIVITY -> measureVisible = true
            BIND_ACTIVITY -> bindVisible = true
            else -> {
                pendingKeepAliveTask?.let(main::removeCallbacks)
                val appContext = activity.applicationContext
                val cl = hostClassLoader ?: fallbackCl
                val task = Runnable {
                    pendingKeepAliveTask = null
                    if (isAppInForeground() && !measureVisible && !bindVisible) {
                        BooheeKeepAliveHook.ensureForegroundKeepAlive(cl, appContext)
                    }
                }
                pendingKeepAliveTask = task
                main.postDelayed(task, KEEP_ALIVE_RESUME_DEBOUNCE_MS)
            }
        }
    }

    private fun onHostActivityPaused(activity: Activity) {
        when (activity.javaClass.name) {
            WEIGHT_ACTIVITY -> {
                measureVisible = false
                lastMeasureClosedAtMs = SystemClock.elapsedRealtime()
            }
            BIND_ACTIVITY -> {
                bindVisible = false
            }
        }
        if (resumedActivity?.get() === activity) {
            resumedActivity = null
            pendingKeepAliveTask?.let(main::removeCallbacks)
            pendingKeepAliveTask = null
            pendingBgStopTask?.let(main::removeCallbacks)
            val stopTask = Runnable {
                pendingBgStopTask = null
                val hasActiveForegroundFlow = OppoAfuRuntime.measure?.active == true ||
                    OppoAfuRuntime.bind?.active == true ||
                    OppoAfuRuntime.scans.values.any { it.active }
                if (!isAppInForeground() && !hasActiveForegroundFlow) {
                    OppoAfuRuntime.stopBackground()
                }
            }
            pendingBgStopTask = stopTask
            main.postDelayed(stopTask, KEEP_ALIVE_BG_STOP_DELAY_MS)
        }
    }

    fun triggerIfForeground(context: Context, mac: String, model: String): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) return false
        val host = resumedActivity?.get()?.takeUnless { it.isFinishing || it.isDestroyed }
        val activeMeasure = OppoAfuRuntime.measure?.let { ticket ->
            ticket.active && (ticket.mac == null || DeviceRegistry.byModel(ticket.model)?.hasSession(ticket.mac) == true)
        } == true
        val activeRuntime = activeMeasure ||
            OppoAfuRuntime.bind?.active == true ||
            OppoAfuRuntime.scans.values.any { it.active }
        val visible = measureVisible || bindVisible
        val now = SystemClock.elapsedRealtime()
        if (!shouldAutoLaunch(
                hasForegroundActivity = host != null,
                measureOrBindVisible = visible,
                hasActiveRuntimeSession = activeRuntime,
                nowMs = now,
                lastAutoLaunchAtMs = lastAutoLaunchAtMs,
                lastMeasureClosedAtMs = lastMeasureClosedAtMs,
            )
        ) {
            if (now - lastSkipLogAtMs >= SKIP_LOG_THROTTLE_MS) {
                lastSkipLogAtMs = now
                val reason = when {
                    host == null -> "no foreground activity"
                    visible -> "measure/bind screen visible"
                    activeRuntime -> "active runtime session"
                    else -> "cooldown"
                }
                BridgeLog.i("AutoMeasureLauncher skipped for $model: $reason")
            }
            return false
        }

        return runCatching {
            val driver = DeviceRegistry.byModel(model)
            if (driver is XiaomiMs3001Driver) {
                driver.prepareHandoffToMeasure(mac)
            }
            val cl = host!!.classLoader
            val keys = cl.loadClass(OppoHostContract.SCALE_MODEL_KEYS)
            val keyMac = OppoReflect.readStatic(keys, "BODY_FAT_DEVICE_MAC") as? String ?: "body_fat_device_mac"
            val keyType = OppoReflect.readStatic(keys, "BODY_FAT_DEVICE_TYPE") as? String ?: "body_fat_device_type"
            val keyVendor = OppoReflect.readStatic(keys, "BODY_FAT_SCALE_VENDOR") as? String ?: "body_fat_scale_vendor"
            val vendorBoohee = OppoReflect.readStatic(keys, "BODY_FAT_VENDOR_BOOHEE") as? String ?: "boohee"
            val measureClass = cl.loadClass(WEIGHT_ACTIVITY)
            val intent = Intent(host, measureClass)
                .putExtra(keyMac, mac)
                .putExtra(keyType, model)
                .putExtra(keyVendor, vendorBoohee)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            lastAutoLaunchAtMs = now
            BridgeLog.i("AutoMeasureLauncher opening BodyFatMeasureActivity for $model on live step-on")
            host.startActivity(intent)
            true
        }.getOrElse { err ->
            BridgeLog.e("AutoMeasureLauncher failed to open weighing page", err)
            false
        }
    }

    internal fun shouldAutoLaunch(
        hasForegroundActivity: Boolean,
        measureOrBindVisible: Boolean,
        hasActiveRuntimeSession: Boolean,
        nowMs: Long,
        lastAutoLaunchAtMs: Long,
        lastMeasureClosedAtMs: Long,
    ): Boolean {
        if (!hasForegroundActivity || measureOrBindVisible || hasActiveRuntimeSession) return false
        if (lastAutoLaunchAtMs > 0L && nowMs - lastAutoLaunchAtMs < AUTO_LAUNCH_COOLDOWN_MS) return false
        if (lastMeasureClosedAtMs > 0L && nowMs - lastMeasureClosedAtMs < MEASURE_CLOSED_COOLDOWN_MS) return false
        return true
    }
}
