package io.github.homoland.ohealthconnect.hook.oppo

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.DeviceRegistry
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.hook.ftms.FtmsSessionRuntime
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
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
    private const val BIND_ACTIVITY = OppoHostContract.BODY_FAT_SCALE_BIND_ACTIVITY
    private const val PAIR_GUIDE_ACTIVITY = OppoHostContract.BODY_FAT_SCALE_PAIR_GUIDE_ACTIVITY
    private const val TREADMILL_CONNECTION_ACTIVITY = OppoHostContract.SPORT_DEVICE_CONNECTION_ACTIVITY
    private const val TREADMILL_RUNNING_ACTIVITY = OppoHostContract.TREADMILL_RUNNING_ACTIVITY
    private const val TREADMILL_GUIDE_ACTIVITY = OppoHostContract.TREADMILL_GUIDE_ACTIVITY
    private const val DEVICE_LIST_ACTIVITY = OppoHostContract.DEVICE_LIST_ACTIVITY
    private const val CAPTURE_ACTIVITY = OppoHostContract.CAPTURE_ACTIVITY

    private val installed = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var hostClassLoader: ClassLoader? = null
    @Volatile private var resumedActivity: WeakReference<Activity>? = null
    @Volatile private var bindActivityRef: WeakReference<Activity>? = null
    @Volatile private var measureVisible = false
    @Volatile private var bindVisible = false
    @Volatile private var pairGuideVisible = false
    private val resumedFtmsActivities: MutableSet<Activity> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    @Volatile private var lastMeasureClosedAtMs = 0L
    @Volatile private var lastAutoLaunchAtMs = 0L
    @Volatile private var lastSkipLogAtMs = 0L
    private var pendingKeepAliveTask: Runnable? = null
    private var pendingBgStopTask: Runnable? = null

    fun install(cl: ClassLoader) {
        hostClassLoader = cl
        if (!installed.compareAndSet(false, true)) return
        XposedApi.hookBefore(Activity::class.java, "onCreate") { chain ->
            val activity = chain.thisObject as? Activity ?: return@hookBefore
            if (activity.packageName != BridgeConstants.TARGET_PACKAGE) return@hookBefore
            runCatching { onHostActivityCreated(activity) }
                .onFailure { BridgeLog.e("AutoMeasureLauncher onCreate failed", it) }
        }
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
        XposedApi.hookAfter(Activity::class.java, "onDestroy") { chain, _ ->
            val activity = chain.thisObject as? Activity ?: return@hookAfter Unit
            if (activity.packageName != BridgeConstants.TARGET_PACKAGE) return@hookAfter Unit
            runCatching { onHostActivityDestroyed(activity) }
                .onFailure { BridgeLog.e("AutoMeasureLauncher onDestroy failed", it) }
            Unit
        }
        XposedApi.hookAfter(Activity::class.java, "onNewIntent") { chain, _ ->
            val activity = chain.thisObject as? Activity ?: return@hookAfter Unit
            if (activity.packageName != BridgeConstants.TARGET_PACKAGE) return@hookAfter Unit
            if (activity.javaClass.name != WEIGHT_ACTIVITY) return@hookAfter Unit
            val newIntent = chain.args.firstOrNull() as? Intent ?: return@hookAfter Unit
            runCatching {
                if (hasBridgedScaleExtras(hostClassLoader ?: activity.classLoader, newIntent) &&
                    !activity.isFinishing && !activity.isDestroyed
                ) {
                    OppoReflect.readField(activity, "l")?.let(::resetMeasureViewModelForRecreate)
                    activity.intent = newIntent
                    activity.recreate()
                }
            }.onFailure { BridgeLog.e("AutoMeasureLauncher onNewIntent failed", it) }
            Unit
        }
    }

    fun activeBindActivity(): WeakReference<Activity>? = bindActivityRef

    fun isBindActivityDead(): Boolean {
        val act = bindActivityRef?.get() ?: return false
        return act.isFinishing || act.isDestroyed
    }

    fun shouldAbortBindFlow(capturedBindActivity: Activity?): Boolean {
        if (capturedBindActivity != null && (capturedBindActivity.isFinishing || capturedBindActivity.isDestroyed)) {
            return true
        }
        return isBindActivityDead()
    }

    fun isAppInForeground(): Boolean =
        resumedActivity?.get()?.let { !it.isFinishing && !it.isDestroyed } == true

    fun isScaleFlowScreenVisible(): Boolean =
        measureVisible || bindVisible || pairGuideVisible

    internal fun shouldSkipScaleKeepAlive(
        activityClassName: String,
        hasActiveFtmsSession: Boolean,
    ): Boolean =
        hasActiveFtmsSession ||
            activityClassName == TREADMILL_CONNECTION_ACTIVITY ||
            activityClassName == TREADMILL_RUNNING_ACTIVITY ||
            activityClassName == TREADMILL_GUIDE_ACTIVITY ||
            activityClassName == DEVICE_LIST_ACTIVITY ||
            activityClassName == CAPTURE_ACTIVITY

    fun isFtmsFlowActive(): Boolean =
        synchronized(resumedFtmsActivities) {
            resumedFtmsActivities.any { !it.isFinishing && !it.isDestroyed }
        } || FtmsSessionRuntime.currentAggregator() != null

    internal fun onHostActivityCreated(
        activity: Activity,
        activityClassName: String = activity.javaClass.name,
    ) {
        if (activityClassName == BIND_ACTIVITY && !activity.isFinishing && !activity.isDestroyed) {
            bindActivityRef = WeakReference(activity)
        }
    }

    internal fun onHostActivityResumed(
        activity: Activity,
        fallbackCl: ClassLoader,
        activityClassName: String = activity.javaClass.name,
    ) {
        resumedActivity = WeakReference(activity)
        pendingBgStopTask?.let(main::removeCallbacks)
        pendingBgStopTask = null

        when (activityClassName) {
            WEIGHT_ACTIVITY -> measureVisible = true
            BIND_ACTIVITY -> {
                bindVisible = true
                bindActivityRef = WeakReference(activity)
            }
            PAIR_GUIDE_ACTIVITY -> pairGuideVisible = true
            TREADMILL_CONNECTION_ACTIVITY, TREADMILL_RUNNING_ACTIVITY, TREADMILL_GUIDE_ACTIVITY -> {
                resumedFtmsActivities.add(activity)
                pendingKeepAliveTask?.let(main::removeCallbacks)
                pendingKeepAliveTask = null
                BooheeKeepAliveHook.cancelPendingRetry()
            }
            else -> {
                pendingKeepAliveTask?.let(main::removeCallbacks)
                pendingKeepAliveTask = null
                if (shouldSkipScaleKeepAlive(activityClassName, FtmsSessionRuntime.currentAggregator() != null)) {
                    BooheeKeepAliveHook.cancelPendingRetry()
                    return
                }
                val appContext = activity.applicationContext
                val cl = hostClassLoader ?: fallbackCl
                val task = Runnable {
                    pendingKeepAliveTask = null
                    if (isAppInForeground() && !isScaleFlowScreenVisible() && !isFtmsFlowActive()) {
                        BooheeKeepAliveHook.ensureForegroundKeepAlive(cl, appContext)
                    }
                }
                pendingKeepAliveTask = task
                main.postDelayed(task, KEEP_ALIVE_RESUME_DEBOUNCE_MS)
            }
        }
    }

    internal fun onHostActivityPaused(
        activity: Activity,
        activityClassName: String = activity.javaClass.name,
    ) {
        when (activityClassName) {
            WEIGHT_ACTIVITY -> {
                measureVisible = false
                lastMeasureClosedAtMs = SystemClock.elapsedRealtime()
            }
            BIND_ACTIVITY -> {
                bindVisible = false
                if (activity.isFinishing && bindActivityRef?.get() === activity) {
                    bindActivityRef = null
                }
            }
            PAIR_GUIDE_ACTIVITY -> {
                pairGuideVisible = false
            }
        }
        resumedFtmsActivities.remove(activity)
        if (resumedActivity?.get() === activity) {
            resumedActivity = null
            pendingKeepAliveTask?.let(main::removeCallbacks)
            pendingKeepAliveTask = null
            BooheeKeepAliveHook.cancelPendingRetry()
            pendingBgStopTask?.let(main::removeCallbacks)
            val stopTask = Runnable {
                pendingBgStopTask = null
                if (!isAppInForeground() && !OppoAfuRuntime.hasActiveForegroundFlow()) {
                    OppoAfuRuntime.stopBackground()
                }
            }
            pendingBgStopTask = stopTask
            main.postDelayed(stopTask, KEEP_ALIVE_BG_STOP_DELAY_MS)
        }
    }

    internal fun onHostActivityDestroyed(
        activity: Activity,
        activityClassName: String = activity.javaClass.name,
    ) {
        if (activityClassName == BIND_ACTIVITY && bindActivityRef?.get() === activity) {
            bindVisible = false
            bindActivityRef = null
        }
        resumedFtmsActivities.remove(activity)
        if (resumedActivity?.get() === activity) {
            resumedActivity = null
        }
    }

    internal fun resetBindStateForTesting() {
        resumedActivity = null
        bindActivityRef = null
        measureVisible = false
        bindVisible = false
        pairGuideVisible = false
        resumedFtmsActivities.clear()
        pendingKeepAliveTask?.let(main::removeCallbacks)
        pendingKeepAliveTask = null
        pendingBgStopTask?.let(main::removeCallbacks)
        pendingBgStopTask = null
        lastMeasureClosedAtMs = 0L
        lastAutoLaunchAtMs = 0L
        lastSkipLogAtMs = 0L
    }

    fun triggerIfForeground(context: Context, mac: String, model: String): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) return false
        val host = resumedActivity?.get()?.takeUnless { it.isFinishing || it.isDestroyed }
        val activeRuntime = OppoAfuRuntime.hasActiveForegroundFlow()
        val visible = isScaleFlowScreenVisible()
        val activeFtms = isFtmsFlowActive()
        val now = SystemClock.elapsedRealtime()
        if (!shouldAutoLaunch(
                hasForegroundActivity = host != null,
                measureOrBindVisible = visible,
                hasActiveRuntimeSession = activeRuntime,
                nowMs = now,
                lastAutoLaunchAtMs = lastAutoLaunchAtMs,
                lastMeasureClosedAtMs = lastMeasureClosedAtMs,
                ftmsFlowActive = activeFtms,
            )
        ) {
            if (now - lastSkipLogAtMs >= SKIP_LOG_THROTTLE_MS) {
                lastSkipLogAtMs = now
                val reason = when {
                    host == null -> "no foreground activity"
                    visible -> "measure/bind screen visible"
                    activeRuntime -> "active runtime session"
                    activeFtms -> "ftms flow active"
                    else -> "cooldown"
                }
                BridgeLog.i("AutoMeasureLauncher skipped for $model: $reason")
            }
            return false
        }

        return runCatching {
            DeviceRegistry.byModel(model)?.prepareHandoffToMeasure(mac)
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

    internal fun resetMeasureViewModelForRecreate(vm: Any) {
        runCatching {
            OppoReflect.readField(vm, "l")?.let { OppoReflect.call(it, "setValue", null) }
            OppoReflect.readField(vm, "m")?.let { OppoReflect.call(it, "setValue", null) }
        }
        for (fieldName in listOf("o", "n")) {
            runCatching {
                val disposable = OppoReflect.readField(vm, fieldName)
                if (disposable != null) {
                    OppoReflect.call(disposable, "dispose")
                    OppoReflect.set(vm, fieldName, null)
                }
            }
        }
        for (boolField in listOf("q", "r", "s")) {
            runCatching { OppoReflect.set(vm, boolField, false) }
        }
        runCatching { OppoReflect.set(vm, "w", null) }
        runCatching { OppoReflect.set(vm, "x", 0.0) }
        runCatching { OppoReflect.set(vm, "z", null) }
    }

    internal fun hasBridgedScaleExtras(cl: ClassLoader, intent: Intent?): Boolean {
        if (intent == null) return false
        val keys = runCatching { cl.loadClass(OppoHostContract.SCALE_MODEL_KEYS) }.getOrNull()
        val keyMac = keys?.let { OppoReflect.readStatic(it, "BODY_FAT_DEVICE_MAC") as? String } ?: "body_fat_device_mac"
        val keyType = keys?.let { OppoReflect.readStatic(it, "BODY_FAT_DEVICE_TYPE") as? String } ?: "body_fat_device_type"
        val keyVendor = keys?.let { OppoReflect.readStatic(it, "BODY_FAT_SCALE_VENDOR") as? String } ?: "body_fat_scale_vendor"
        val vendorBoohee = keys?.let { OppoReflect.readStatic(it, "BODY_FAT_VENDOR_BOOHEE") as? String } ?: "boohee"
        val mac = intent.getStringExtra(keyMac) ?: intent.getStringExtra("mac") ?: intent.getStringExtra("device_mac")
        val model = intent.getStringExtra(keyType)
        val vendor = intent.getStringExtra(keyVendor)
        return hasBridgedScaleIntentExtras(mac, model, vendor, vendorBoohee)
    }

    internal fun hasBridgedScaleIntentExtras(
        mac: String?,
        model: String?,
        vendor: String?,
        vendorBoohee: String = "boohee",
    ): Boolean {
        val hasModel = !model.isNullOrBlank() && DeviceRegistry.byModel(model.trim()) != null
        val hasBooheeVendor = vendor.equals(vendorBoohee, ignoreCase = true)
        return hasModel || (!mac.isNullOrBlank() && (hasBooheeVendor || vendor.isNullOrBlank()))
    }

    internal fun shouldAutoLaunch(
        hasForegroundActivity: Boolean,
        measureOrBindVisible: Boolean,
        hasActiveRuntimeSession: Boolean,
        nowMs: Long,
        lastAutoLaunchAtMs: Long,
        lastMeasureClosedAtMs: Long,
        ftmsFlowActive: Boolean = false,
    ): Boolean {
        if (!hasForegroundActivity || measureOrBindVisible || hasActiveRuntimeSession || ftmsFlowActive) return false
        if (lastAutoLaunchAtMs > 0L && nowMs - lastAutoLaunchAtMs < AUTO_LAUNCH_COOLDOWN_MS) return false
        if (lastMeasureClosedAtMs > 0L && nowMs - lastMeasureClosedAtMs < MEASURE_CLOSED_COOLDOWN_MS) return false
        return true
    }
}
