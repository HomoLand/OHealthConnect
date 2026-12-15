package io.github.homoland.ohealthconnect.healthconnect

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.hook.oppo.HealthConnectHook
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class HealthConnectBridgeActivity : Activity() {
    companion object {
        private const val REQ_HC_PERMS = 1042
        private const val ACTION_HEALTH_HOME_SETTINGS = "android.health.connect.action.HEALTH_HOME_SETTINGS"
        private const val ACTION_MANAGE_HEALTH_PERMISSIONS = "android.health.connect.action.MANAGE_HEALTH_PERMISSIONS"
        internal const val LAUNCHER_ALIAS_SUFFIX = ".LauncherAlias"

        internal fun isLauncherAliasEnabled(componentState: Int): Boolean =
            componentState == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

        internal fun nextLauncherAliasState(currentlyVisible: Boolean): Int =
            if (currentlyVisible) {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            }

        internal fun parseCustomLookbackDays(raw: String): Int? =
            raw.trim()
                .toIntOrNull()
                ?.takeIf { it in HealthConnectSyncPolicy.MIN_LOOKBACK_DAYS..HealthConnectSyncPolicy.MAX_LOOKBACK_DAYS }

        internal fun resolveLastAutoSyncMsAfterPermissionResult(
            currentLastAutoSyncRequestMs: Long,
            newlyGrantedAny: Boolean,
        ): Long = if (newlyGrantedAny) 0L else currentLastAutoSyncRequestMs
    }

    private data class PermissionEntry(
        val permission: String,
        val title: String,
        val sourceHint: String,
        val minApi: Int = 34,
    )

    private val entries = listOf(
        PermissionEntry(
            permission = "android.permission.health.WRITE_LEAN_BODY_MASS",
            title = "去脂体重",
            sourceHint = "体脂秤",
        ),
        PermissionEntry(
            permission = "android.permission.health.WRITE_BONE_MASS",
            title = "骨量",
            sourceHint = "体脂秤",
        ),
        PermissionEntry(
            permission = "android.permission.health.WRITE_BODY_WATER_MASS",
            title = "体水分",
            sourceHint = "体脂秤",
        ),
        PermissionEntry(
            permission = "android.permission.health.WRITE_BASAL_METABOLIC_RATE",
            title = "基础代谢率",
            sourceHint = "体脂秤",
        ),
        PermissionEntry(
            permission = "android.permission.health.WRITE_SKIN_TEMPERATURE",
            title = "皮肤温度",
            sourceHint = "手表，Android 15+",
            minApi = 35,
        ),
        PermissionEntry(
            permission = PlatformHealthConnectApi34.PERM_ACTIVE_CALORIES,
            title = "活动消耗卡路里",
            sourceHint = "日常与运动",
        ),
    )

    private lateinit var contentLayout: LinearLayout
    private val mainHandler = Handler(Looper.getMainLooper())
    private var syncStatus: SyncProgressSnapshot? = null
    private var activeRequestId: String? = null
    private var syncAckReceived: Boolean = false
    private var statusReceiverRegistered: Boolean = false
    private var lastAutoSyncRequestMs: Long = 0L
    private var lastRequestedPermissions: Set<String> = emptySet()
    private var activeDialog: AlertDialog? = null

    private val renderRunnable = Runnable {
        if (!isFinishing && !isDestroyed) render()
    }

    private val companionPrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (HealthConnectCompanionStore.isStatusPrefKey(key)) {
            mainHandler.removeCallbacks(renderRunnable)
            mainHandler.post(renderRunnable)
        }
    }

    private val ackTimeoutRunnable = Runnable {
        if (isFinishing || isDestroyed) return@Runnable
        if (activeRequestId != null && !syncAckReceived) {
            syncStatus = SyncProgressSnapshot.error("未收到 OPPO 健康响应，请重启 OPPO 健康后再试")
            activeRequestId = null
            render()
        }
    }

    private val stallTimeoutRunnable = Runnable {
        if (isFinishing || isDestroyed) return@Runnable
        if (activeRequestId != null && syncStatus?.isRunning == true) {
            syncStatus = SyncProgressSnapshot.error("同步超时，请稍后重试")
            activeRequestId = null
            render()
        }
    }

    private val syncStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != HealthConnectSyncStatus.ACTION_HC_SYNC_STATUS) return
            val expectedReqId = activeRequestId ?: return
            val incomingReqId = intent.getStringExtra(HealthConnectSyncStatus.EXTRA_REQUEST_ID)
            if (incomingReqId != expectedReqId) return
            @Suppress("DEPRECATION")
            val hostProof = intent.getParcelableExtra<PendingIntent>(HealthConnectHook.EXTRA_HOST_PROOF)
            val expectedHostUid = runCatching {
                packageManager.getApplicationInfo(BridgeConstants.TARGET_PACKAGE, 0).uid
            }.getOrNull() ?: return
            val senderValid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                sentFromPackage == BridgeConstants.TARGET_PACKAGE && sentFromUid == expectedHostUid
            } else {
                true
            }
            if (!senderValid ||
                expectedHostUid / 100000 != applicationInfo.uid / 100000 ||
                hostProof == null ||
                hostProof.creatorPackage != BridgeConstants.TARGET_PACKAGE ||
                hostProof.creatorUid != expectedHostUid
            ) {
                return
            }
            val snapshot = SyncProgressSnapshot(
                state = intent.getStringExtra(HealthConnectSyncStatus.EXTRA_STATE)
                    ?: HealthConnectSyncStatus.STATE_DONE,
                step = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_STEP, 0),
                totalSteps = intent.getIntExtra(
                    HealthConnectSyncStatus.EXTRA_TOTAL_STEPS,
                    HealthConnectSyncStatus.TOTAL_STEPS,
                ),
                stageLabel = intent.getStringExtra(HealthConnectSyncStatus.EXTRA_STAGE_LABEL).orEmpty(),
                fullBackfill = intent.getBooleanExtra(HealthConnectSyncStatus.EXTRA_FULL_BACKFILL, false),
                lookbackDays = intent.getIntExtra(
                    HealthConnectSyncStatus.EXTRA_LOOKBACK_DAYS,
                    HealthConnectSyncPolicy.DEFAULT_LOOKBACK_DAYS,
                ),
                hostWritten = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_HOST_WRITTEN, 0),
                companionWritten = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_COMPANION_WRITTEN, 0),
                hrvCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_HRV_COUNT, 0),
                scaleHostCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_SCALE_HOST_COUNT, 0),
                spo2Count = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_SPO2_COUNT, 0),
                hrCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_HR_COUNT, 0),
                sleepCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_SLEEP_COUNT, 0),
                dailyActivityCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_DAILY_ACTIVITY_COUNT, 0),
                distanceCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_DISTANCE_COUNT, 0),
                scaleCompanionCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_SCALE_COMPANION_COUNT, 0),
                skinTempCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_SKIN_TEMP_COUNT, 0),
                activeCalCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_ACTIVE_CAL_COUNT, 0),
                cleanedCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_CLEANED_COUNT, 0),
                failedStages = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_FAILED_STAGES, 0),
                errorMessage = intent.getStringExtra(HealthConnectSyncStatus.EXTRA_ERROR_MESSAGE),
            )
            mainHandler.removeCallbacks(ackTimeoutRunnable)
            syncAckReceived = true
            syncStatus = snapshot
            if (snapshot.isRunning) {
                mainHandler.removeCallbacks(stallTimeoutRunnable)
                val timeoutMs = if (snapshot.fullBackfill && snapshot.lookbackDays > 30) 120_000L else 45_000L
                mainHandler.postDelayed(stallTimeoutRunnable, timeoutMs)
            } else {
                mainHandler.removeCallbacks(stallTimeoutRunnable)
                activeRequestId = null
                if (snapshot.state == HealthConnectSyncStatus.STATE_DONE && snapshot.totalWritten > 0) {
                    HealthConnectCompanionStore.recordSuccess(
                        this@HealthConnectBridgeActivity,
                        snapshot.totalWritten,
                        System.currentTimeMillis(),
                    )
                }
            }
            render()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyExcludeFromRecents(HealthConnectCompanionStore.isExcludeFromRecents(this))
        val p = palette()
        val root = ScrollView(this).apply {
            setBackgroundColor(p.pageBg)
            overScrollMode = View.OVER_SCROLL_NEVER
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                view.setPadding(dp(16), dp(20) + bars.top, dp(16), dp(24) + bars.bottom)
                insets
            }
        }
        contentLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(contentLayout, MATCH_PARENT, WRAP_CONTENT)
        setContentView(root)
        applySystemBarsAppearance(dark = p.isDark)
        if (savedInstanceState != null) {
            activeRequestId = savedInstanceState.getString("hc_req_id")
            syncAckReceived = savedInstanceState.getBoolean("hc_ack", false)
            lastAutoSyncRequestMs = savedInstanceState.getLong("hc_last_auto_ms", 0L)
            lastRequestedPermissions = savedInstanceState.getStringArrayList("hc_req_perms")?.toSet().orEmpty()
            val savedState = savedInstanceState.getString("hc_state")
            if (savedState != null) {
                syncStatus = SyncProgressSnapshot(
                    state = savedState,
                    step = savedInstanceState.getInt("hc_step", 0),
                    totalSteps = savedInstanceState.getInt("hc_total_steps", HealthConnectSyncStatus.TOTAL_STEPS),
                    stageLabel = savedInstanceState.getString("hc_stage").orEmpty(),
                    fullBackfill = savedInstanceState.getBoolean("hc_full", false),
                    lookbackDays = savedInstanceState.getInt("hc_days", HealthConnectSyncPolicy.DEFAULT_LOOKBACK_DAYS),
                    hostWritten = savedInstanceState.getInt("hc_host_written", 0),
                    companionWritten = savedInstanceState.getInt("hc_comp_written", 0),
                    hrvCount = savedInstanceState.getInt("hc_hrv", 0),
                    scaleHostCount = savedInstanceState.getInt("hc_scale_host", 0),
                    spo2Count = savedInstanceState.getInt("hc_spo2", 0),
                    hrCount = savedInstanceState.getInt("hc_hr", 0),
                    sleepCount = savedInstanceState.getInt("hc_sleep", 0),
                    dailyActivityCount = savedInstanceState.getInt("hc_daily", 0),
                    distanceCount = savedInstanceState.getInt("hc_dist", 0),
                    scaleCompanionCount = savedInstanceState.getInt("hc_scale_comp", 0),
                    skinTempCount = savedInstanceState.getInt("hc_skin_temp", 0),
                    activeCalCount = savedInstanceState.getInt("hc_active_cal", 0),
                    cleanedCount = savedInstanceState.getInt("hc_cleaned", 0),
                    failedStages = savedInstanceState.getInt("hc_failed", 0),
                    errorMessage = savedInstanceState.getString("hc_err"),
                )
            }
            if (activeRequestId != null) {
                if (syncAckReceived) {
                    val timeoutMs = if (syncStatus?.fullBackfill == true && (syncStatus?.lookbackDays ?: 30) > 30) {
                        120_000L
                    } else {
                        45_000L
                    }
                    mainHandler.postDelayed(stallTimeoutRunnable, timeoutMs)
                } else {
                    mainHandler.postDelayed(ackTimeoutRunnable, 6_000L)
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 34 && !statusReceiverRegistered) {
            runCatching {
                registerReceiver(
                    syncStatusReceiver,
                    IntentFilter(HealthConnectSyncStatus.ACTION_HC_SYNC_STATUS),
                    Context.RECEIVER_EXPORTED,
                )
                statusReceiverRegistered = true
            }
        }
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        activeRequestId?.let { outState.putString("hc_req_id", it) }
        outState.putBoolean("hc_ack", syncAckReceived)
        outState.putLong("hc_last_auto_ms", lastAutoSyncRequestMs)
        if (lastRequestedPermissions.isNotEmpty()) {
            outState.putStringArrayList("hc_req_perms", ArrayList(lastRequestedPermissions))
        }
        syncStatus?.let { snap ->
            outState.putString("hc_state", snap.state)
            outState.putInt("hc_step", snap.step)
            outState.putInt("hc_total_steps", snap.totalSteps)
            outState.putString("hc_stage", snap.stageLabel)
            outState.putBoolean("hc_full", snap.fullBackfill)
            outState.putInt("hc_days", snap.lookbackDays)
            outState.putInt("hc_host_written", snap.hostWritten)
            outState.putInt("hc_comp_written", snap.companionWritten)
            outState.putInt("hc_hrv", snap.hrvCount)
            outState.putInt("hc_scale_host", snap.scaleHostCount)
            outState.putInt("hc_spo2", snap.spo2Count)
            outState.putInt("hc_hr", snap.hrCount)
            outState.putInt("hc_sleep", snap.sleepCount)
            outState.putInt("hc_daily", snap.dailyActivityCount)
            outState.putInt("hc_dist", snap.distanceCount)
            outState.putInt("hc_scale_comp", snap.scaleCompanionCount)
            outState.putInt("hc_skin_temp", snap.skinTempCount)
            outState.putInt("hc_active_cal", snap.activeCalCount)
            outState.putInt("hc_cleaned", snap.cleanedCount)
            outState.putInt("hc_failed", snap.failedStages)
            snap.errorMessage?.let { outState.putString("hc_err", it) }
        }
    }

    override fun onDestroy() {
        dismissActiveDialog()
        mainHandler.removeCallbacks(ackTimeoutRunnable)
        mainHandler.removeCallbacks(stallTimeoutRunnable)
        mainHandler.removeCallbacks(renderRunnable)
        if (statusReceiverRegistered) {
            runCatching { unregisterReceiver(syncStatusReceiver) }
            statusReceiverRegistered = false
        }
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        HealthConnectCompanionStore.registerPrefsListener(this, companionPrefsListener)
    }

    override fun onStop() {
        HealthConnectCompanionStore.unregisterPrefsListener(this, companionPrefsListener)
        mainHandler.removeCallbacks(renderRunnable)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        applyExcludeFromRecents(HealthConnectCompanionStore.isExcludeFromRecents(this))
        refreshAndSync()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_HC_PERMS) {
            val prevRequested = lastRequestedPermissions.ifEmpty { permissions.toSet() }
            lastRequestedPermissions = emptySet()
            val newlyGrantedAny = prevRequested.any {
                checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            }
            if (prevRequested.isNotEmpty() && !newlyGrantedAny) {
                openHealthConnectPermissions()
            }
            lastAutoSyncRequestMs = resolveLastAutoSyncMsAfterPermissionResult(lastAutoSyncRequestMs, newlyGrantedAny)
            refreshAndSync()
        }
    }

    private fun openHealthConnectPermissions() {
        runCatching {
            startActivity(
                Intent(ACTION_MANAGE_HEALTH_PERMISSIONS)
                    .putExtra(Intent.EXTRA_PACKAGE_NAME, packageName),
            )
        }.onFailure {
            runCatching { startActivity(Intent(ACTION_HEALTH_HOME_SETTINGS)) }
        }
    }

    private fun refreshAndSync() {
        HealthConnectCompanionWriter.flushAsync(this) { summary ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    if (summary.insertedCount > 0 && syncStatus == null) {
                        syncStatus = SyncProgressSnapshot(
                            state = HealthConnectSyncStatus.STATE_DONE,
                            companionWritten = summary.insertedCount,
                            scaleCompanionCount = summary.scaleInsertedCount,
                            skinTempCount = summary.skinTempInsertedCount,
                            activeCalCount = summary.activeCalInsertedCount,
                            stageLabel = "同步完成",
                        )
                    }
                    render()
                }
            }
        }
        val now = SystemClock.elapsedRealtime()
        if (hasAnyCompanionPermission() &&
            syncStatus?.isRunning != true &&
            now - lastAutoSyncRequestMs >= 10_000L
        ) {
            lastAutoSyncRequestMs = now
            requestHostSync(showFeedback = false)
        }
        render()
    }

    private fun applySystemBarsAppearance(dark: Boolean) {
        val controller = window.insetsController ?: return
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        controller.setSystemBarsAppearance(if (dark) 0 else mask, mask)
    }

    private fun hasAnyCompanionPermission(): Boolean =
        Build.VERSION.SDK_INT >= 34 &&
            entries.any { Build.VERSION.SDK_INT >= it.minApi && checkSelfPermission(it.permission) == PackageManager.PERMISSION_GRANTED }

    private fun launcherAliasComponent(): ComponentName =
        ComponentName(packageName, "$packageName$LAUNCHER_ALIAS_SUFFIX")

    private fun isLauncherIconVisible(): Boolean =
        runCatching {
            isLauncherAliasEnabled(packageManager.getComponentEnabledSetting(launcherAliasComponent()))
        }.getOrDefault(false)

    private fun toggleLauncherIcon() {
        runCatching {
            packageManager.setComponentEnabledSetting(
                launcherAliasComponent(),
                nextLauncherAliasState(isLauncherIconVisible()),
                PackageManager.DONT_KILL_APP,
            )
        }
        render()
    }

    private fun applyExcludeFromRecents(exclude: Boolean) {
        runCatching {
            val am = getSystemService(ActivityManager::class.java) ?: return
            val targetTask = am.appTasks.firstOrNull {
                runCatching { it.taskInfo.taskId == taskId }.getOrDefault(false)
            } ?: return
            targetTask.setExcludeFromRecents(exclude)
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean =
        getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true

    private fun requestIgnoreBatteryOptimizations() {
        val targetIntent = if (!isIgnoringBatteryOptimizations()) {
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        }
        runCatching {
            startActivity(targetIntent)
        }.onFailure {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
                )
            }
        }
    }

    private fun dismissActiveDialog() {
        val current = activeDialog
        activeDialog = null
        if (current != null && current.isShowing) {
            runCatching { current.dismiss() }
        }
    }

    private fun requestHostSync(
        showFeedback: Boolean,
        fullBackfill: Boolean = false,
        lookbackDays: Int = HealthConnectSyncPolicy.DEFAULT_LOOKBACK_DAYS,
    ): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        if (showFeedback && syncStatus?.isRunning == true) return false
        val clampedDays = HealthConnectSyncPolicy.clampLookbackDays(lookbackDays)

        val requestId = UUID.randomUUID().toString()
        val callerProof = PendingIntent.getBroadcast(
            this,
            0,
            Intent(HealthConnectHook.ACTION_CALLER_PROOF).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val dispatched = runCatching {
            val syncIntent = Intent(HealthConnectHook.ACTION_REQUEST_HC_SYNC)
                .setPackage(BridgeConstants.TARGET_PACKAGE)
                .putExtra(HealthConnectHook.EXTRA_CALLER_PROOF, callerProof)
                .putExtra(HealthConnectHook.EXTRA_FULL_BACKFILL, fullBackfill)
                .putExtra(HealthConnectHook.EXTRA_LOOKBACK_DAYS, clampedDays)
                .putExtra(HealthConnectHook.EXTRA_REQUEST_ID, requestId)
                .putExtra(HealthConnectHook.EXTRA_EMIT_STATUS, showFeedback)
            val options = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
            sendBroadcast(syncIntent, null, options)
        }.onFailure { err ->
            if (showFeedback) {
                mainHandler.removeCallbacks(ackTimeoutRunnable)
                mainHandler.removeCallbacks(stallTimeoutRunnable)
                activeRequestId = null
                syncAckReceived = false
                syncStatus = SyncProgressSnapshot.error("无法发送同步请求：${err.javaClass.simpleName}")
                render()
            }
        }.isSuccess
        if (showFeedback && dispatched) {
            mainHandler.removeCallbacks(ackTimeoutRunnable)
            mainHandler.removeCallbacks(stallTimeoutRunnable)
            activeRequestId = requestId
            syncAckReceived = false
            syncStatus = SyncProgressSnapshot.connecting(fullBackfill, clampedDays)
            render()
            mainHandler.postDelayed(ackTimeoutRunnable, 6_000L)
        }
        return dispatched
    }

    private fun showHistoryBackfillDialog() {
        if (isFinishing || isDestroyed) return
        dismissActiveDialog()
        val presets = HealthConnectSyncPolicy.PRESET_LOOKBACK_DAYS
        val labels = (presets.map { days ->
            if (days >= 365) "近 1 年" else "近 $days 天"
        } + "自定义天数...").toTypedArray()
        val dialog = AlertDialog.Builder(this)
            .setTitle("同步历史数据")
            .setItems(labels) { _, which ->
                if (which < presets.size) {
                    val days = presets[which]
                    if (requestHostSync(showFeedback = true, fullBackfill = true, lookbackDays = days)) {
                        HealthConnectCompanionStore.setLastLookbackDays(this, days)
                    }
                } else {
                    showCustomDaysDialog()
                }
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        activeDialog = dialog
        dialog.show()
    }

    private fun showCustomDaysDialog() {
        if (isFinishing || isDestroyed) return
        dismissActiveDialog()
        val builder = AlertDialog.Builder(this)
        val dialogContext = builder.context
        val p = palette()
        val input = EditText(dialogContext).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(4))
            imeOptions = EditorInfo.IME_ACTION_DONE
            setTextColor(p.textPrimary)
            setHintTextColor(p.textSecondary)
            setText(HealthConnectCompanionStore.lastLookbackDays(this@HealthConnectBridgeActivity).toString())
            setSelection(text.length)
            hint = "请输入 ${HealthConnectSyncPolicy.MIN_LOOKBACK_DAYS} ~ ${HealthConnectSyncPolicy.MAX_LOOKBACK_DAYS} 天"
        }
        val container = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(input)
        }
        val dialog = builder
            .setTitle("自定义回溯天数")
            .setMessage("输入需要重新同步的历史天数，范围 ${HealthConnectSyncPolicy.MIN_LOOKBACK_DAYS} ~ ${HealthConnectSyncPolicy.MAX_LOOKBACK_DAYS} 天")
            .setView(container)
            .setPositiveButton("开始同步", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }
        activeDialog = dialog
        dialog.show()

        val submitDays = {
            val days = parseCustomLookbackDays(input.text?.toString().orEmpty())
            if (days == null) {
                val msg = "请输入 ${HealthConnectSyncPolicy.MIN_LOOKBACK_DAYS} ~ ${HealthConnectSyncPolicy.MAX_LOOKBACK_DAYS} 之间的整数"
                input.error = msg
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            } else {
                input.error = null
                if (requestHostSync(showFeedback = true, fullBackfill = true, lookbackDays = days)) {
                    HealthConnectCompanionStore.setLastLookbackDays(this, days)
                }
                dialog.dismiss()
            }
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            submitDays()
        }
        input.setOnEditorActionListener { _, actionId, event ->
            val isDone = actionId == EditorInfo.IME_ACTION_DONE ||
                (actionId == EditorInfo.IME_NULL && event?.action == KeyEvent.ACTION_DOWN && event?.keyCode == KeyEvent.KEYCODE_ENTER)
            if (isDone) {
                submitDays()
                true
            } else {
                false
            }
        }
    }

    private fun render() {
        if (isFinishing || isDestroyed) return
        val p = palette()
        contentLayout.removeAllViews()

        contentLayout.addView(
            TextView(this).apply {
                text = "OHealth Connect"
                setTextColor(p.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            },
        )
        contentLayout.addView(
            TextView(this).apply {
                text = "Health Connect 补充写入"
                setTextColor(p.textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, dp(4), 0, dp(20))
            },
        )

        val applicable = entries.filter { Build.VERSION.SDK_INT >= it.minApi }
        val ungranted = applicable.filter {
            checkSelfPermission(it.permission) != PackageManager.PERMISSION_GRANTED
        }
        val queued = HealthConnectCompanionStore.pendingCount(this)
        val lastSyncMs = HealthConnectCompanionStore.lastSyncTimeMs(this)
        val lastCount = HealthConnectCompanionStore.lastInsertedCount(this)

        val groupStatus = when {
            Build.VERSION.SDK_INT < 34 -> "需 Android 14+"
            lastSyncMs > 0L -> {
                val formatted = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(lastSyncMs))
                "最近写入 $formatted（$lastCount 条）"
            }
            queued > 0 -> "待同步 $queued 组"
            else -> ""
        }
        contentLayout.addView(sectionHeader("补充写入权限", groupStatus, p))

        val statusCard = cardContainer(p)
        entries.forEachIndexed { idx, entry ->
            val supported = Build.VERSION.SDK_INT >= entry.minApi
            val granted = supported && checkSelfPermission(entry.permission) == PackageManager.PERMISSION_GRANTED
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(13), dp(16), dp(13))
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(12)
                }
            }
            textCol.addView(
                TextView(this).apply {
                    text = entry.title
                    setTextColor(p.textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                },
            )
            textCol.addView(
                TextView(this).apply {
                    text = entry.sourceHint
                    setTextColor(p.textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(0, dp(2), 0, 0)
                },
            )
            row.addView(textCol)
            row.addView(
                TextView(this).apply {
                    text = when {
                        !supported -> "不支持"
                        granted -> "已授权"
                        else -> "未授权"
                    }
                    setTextColor(
                        when {
                            !supported -> p.textSecondary
                            granted -> p.okFg
                            else -> p.warnFg
                        },
                    )
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    background = roundedRect(
                        when {
                            !supported -> p.tonalBg
                            granted -> p.okBg
                            else -> p.warnBg
                        },
                        dp(10).toFloat(),
                    )
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                },
            )
            statusCard.addView(row)
            if (idx < entries.lastIndex) {
                statusCard.addView(hairlineDivider(p))
            }
        }
        contentLayout.addView(statusCard)

        syncStatus?.let { status ->
            val bannerFg = if (status.isError) p.warnFg else p.accent
            val bannerBg = if (status.isError) p.warnBg else p.bannerBg
            val banner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedRect(bannerBg, dp(14).toFloat())
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = dp(12)
                }
            }
            banner.addView(
                TextView(this).apply {
                    text = HealthConnectSyncStatus.formatBannerText(status)
                    setTextColor(bannerFg)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                },
            )
            if (status.isRunning) {
                banner.addView(
                    ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(4)).apply {
                            topMargin = dp(8)
                        }
                        progressTintList = ColorStateList.valueOf(p.accent)
                        indeterminateTintList = ColorStateList.valueOf(p.accent)
                        progressBackgroundTintList = ColorStateList.valueOf(p.divider)
                        if (status.step <= 0) {
                            isIndeterminate = true
                        } else {
                            isIndeterminate = false
                            val maxProgress = status.totalSteps.coerceAtLeast(1) * 100
                            max = maxProgress
                            progress = (status.step * 100).coerceIn(0, maxProgress)
                        }
                    },
                )
            }
            contentLayout.addView(banner)
        }

        if (Build.VERSION.SDK_INT >= 34) {
            val isSyncing = syncStatus?.isRunning == true
            if (ungranted.isNotEmpty()) {
                contentLayout.addView(
                    capsuleButton(
                        title = "授予写入权限（${ungranted.size} 项）",
                        bgColor = p.accent,
                        fgColor = Color.WHITE,
                        rippleColor = 0x33FFFFFF,
                        topMarginDp = 16,
                    ) {
                        val toRequest = ungranted.map { it.permission }
                        lastRequestedPermissions = toRequest.toSet()
                        requestPermissions(toRequest.toTypedArray(), REQ_HC_PERMS)
                    },
                )
            }

            val syncPrimary = ungranted.isEmpty()
            contentLayout.addView(
                capsuleButton(
                    title = if (isSyncing) "正在同步..." else "立即同步",
                    bgColor = if (syncPrimary) p.accent else p.tonalBg,
                    fgColor = if (syncPrimary) Color.WHITE else p.tonalFg,
                    rippleColor = if (syncPrimary) 0x33FFFFFF else p.divider,
                    topMarginDp = if (ungranted.isNotEmpty()) 10 else 16,
                ) {
                    if (!isSyncing) requestHostSync(showFeedback = true)
                }.apply {
                    isEnabled = !isSyncing
                    alpha = if (isSyncing) 0.55f else 1f
                },
            )
        }

        contentLayout.addView(sectionHeader("有氧器材", "", p, topMarginDp = 22))
        val cardioCard = cardContainer(p)
        val bleHrsEnabled = HealthConnectCompanionStore.isBleHrsBroadcastEnabled(this)
        cardioCard.addView(
            settingRow(
                title = "蓝牙心率广播",
                subtitle = if (bleHrsEnabled) {
                    "连接有氧器材时向器材广播手表心率，周围蓝牙设备可见"
                } else {
                    "开启后，连接有氧器材时向外广播手表心率，周围蓝牙设备可见"
                },
                p = p,
                badgeText = if (bleHrsEnabled) "已开启" else "已关闭",
                badgeTone = if (bleHrsEnabled) BadgeTone.OK else BadgeTone.NEUTRAL,
            ) {
                HealthConnectCompanionStore.setBleHrsBroadcastEnabled(this, !bleHrsEnabled)
                render()
            },
        )
        contentLayout.addView(cardioCard)

        contentLayout.addView(sectionHeader("相关设置", "", p, topMarginDp = 22))
        val settingsCard = cardContainer(p)
        val launcherVisible = isLauncherIconVisible()
        settingsCard.addView(
            settingRow(
                title = "显示桌面图标",
                subtitle = if (launcherVisible) {
                    "已在桌面显示图标，可前往系统应用详情开启后台运行与关联启动"
                } else {
                    "开启后在桌面显示图标，便于在 ColorOS 设置后台运行与关联启动"
                },
                p = p,
                badgeText = if (launcherVisible) "已显示" else "已隐藏",
                badgeTone = if (launcherVisible) BadgeTone.OK else BadgeTone.NEUTRAL,
            ) {
                toggleLauncherIcon()
            },
        )
        val excludeFromRecents = HealthConnectCompanionStore.isExcludeFromRecents(this)
        settingsCard.addView(hairlineDivider(p))
        settingsCard.addView(
            settingRow(
                title = "从最近任务隐藏",
                subtitle = if (excludeFromRecents) {
                    "退出后不显示在最近任务列表，避免误划清理"
                } else {
                    "隐藏后不显示在最近任务列表，避免误划清理"
                },
                p = p,
                badgeText = if (excludeFromRecents) "已隐藏" else "已显示",
                badgeTone = if (excludeFromRecents) BadgeTone.OK else BadgeTone.NEUTRAL,
            ) {
                val next = !excludeFromRecents
                HealthConnectCompanionStore.setExcludeFromRecents(this, next)
                applyExcludeFromRecents(next)
                render()
            },
        )
        if (Build.VERSION.SDK_INT >= 34) {
            val isSyncing = syncStatus?.isRunning == true
            val batteryIgnored = isIgnoringBatteryOptimizations()
            val ipcBlocked = HealthConnectCompanionStore.lastBackgroundIpcBlockedMs(this) > 0L
            settingsCard.addView(hairlineDivider(p))
            settingsCard.addView(
                settingRow(
                    title = "允许后台运行",
                    subtitle = when {
                        ipcBlocked -> "近期后台同步被系统拦截，请点击前往应用详情开启「允许关联启动」与「允许完全后台行为」，并勿从最近任务划掉或强行停止"
                        batteryIgnored -> "已允许忽略电池优化，点击可前往应用详情开启「允许关联启动」"
                        !launcherVisible -> "申请忽略电池优化；若 ColorOS 未显示后台/关联启动项，请先开启上方「显示桌面图标」"
                        else -> "直接申请忽略电池优化，便于后台自动同步"
                    },
                    p = p,
                    badgeText = when {
                        ipcBlocked -> "关联启动受限"
                        batteryIgnored -> "已允许"
                        else -> "未允许"
                    },
                    badgeTone = if (batteryIgnored && !ipcBlocked) BadgeTone.OK else BadgeTone.WARN,
                ) {
                    requestIgnoreBatteryOptimizations()
                },
            )
            settingsCard.addView(hairlineDivider(p))
            settingsCard.addView(
                settingRow(
                    title = "同步历史数据",
                    subtitle = "选择回溯天数重新同步，并修复睡眠漏传与步数/热量重叠",
                    p = p,
                ) {
                    if (!isSyncing) showHistoryBackfillDialog()
                }.apply {
                    isEnabled = !isSyncing
                    isClickable = !isSyncing
                    alpha = if (isSyncing) 0.55f else 1f
                },
            )
            settingsCard.addView(hairlineDivider(p))
            settingsCard.addView(
                settingRow(
                    title = "打开 Health Connect",
                    subtitle = "查看同步数据与管理应用权限",
                    p = p,
                ) {
                    runCatching {
                        startActivity(Intent(ACTION_HEALTH_HOME_SETTINGS))
                    }.onFailure {
                        runCatching {
                            startActivity(
                                Intent(ACTION_MANAGE_HEALTH_PERMISSIONS)
                                    .putExtra(Intent.EXTRA_PACKAGE_NAME, packageName),
                            )
                        }
                    }
                },
            )
        }
        contentLayout.addView(settingsCard)
    }

    private fun sectionHeader(title: String, trailing: String, p: Palette, topMarginDp: Int = 0): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(topMarginDp), dp(4), dp(8))
            addView(
                TextView(this@HealthConnectBridgeActivity).apply {
                    text = title
                    setTextColor(p.textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                },
            )
            if (trailing.isNotEmpty()) {
                addView(
                    TextView(this@HealthConnectBridgeActivity).apply {
                        text = trailing
                        setTextColor(p.textSecondary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    },
                )
            }
        }

    private fun cardContainer(p: Palette): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(p.cardBg, dp(18).toFloat())
            clipToOutline = true
        }

    private fun hairlineDivider(p: Palette): View =
        View(this).apply {
            setBackgroundColor(p.divider)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 1).apply {
                marginStart = dp(16)
            }
        }

    private fun capsuleButton(
        title: String,
        bgColor: Int,
        fgColor: Int,
        rippleColor: Int,
        topMarginDp: Int,
        onClick: () -> Unit,
    ): Button = Button(this).apply {
        text = title
        isAllCaps = false
        stateListAnimator = null
        elevation = 0f
        setTextColor(fgColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = rippleRect(bgColor, dp(24).toFloat(), rippleColor)
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(48)).apply {
            topMargin = dp(topMarginDp)
        }
        setOnClickListener { onClick() }
    }

    private enum class BadgeTone { OK, WARN, NEUTRAL }

    private fun settingRow(
        title: String,
        subtitle: String,
        p: Palette,
        badgeText: String? = null,
        badgeTone: BadgeTone = BadgeTone.NEUTRAL,
        onClick: () -> Unit,
    ): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rippleRect(p.cardBg, 0f, p.divider)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            val textCol = LinearLayout(this@HealthConnectBridgeActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(12)
                }
            }
            textCol.addView(
                TextView(this@HealthConnectBridgeActivity).apply {
                    text = title
                    setTextColor(p.textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                },
            )
            textCol.addView(
                TextView(this@HealthConnectBridgeActivity).apply {
                    text = subtitle
                    setTextColor(p.textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(0, dp(2), 0, 0)
                },
            )
            addView(textCol)
            if (badgeText != null) {
                val (fg, bg) = when (badgeTone) {
                    BadgeTone.OK -> p.okFg to p.okBg
                    BadgeTone.WARN -> p.warnFg to p.warnBg
                    BadgeTone.NEUTRAL -> p.textSecondary to p.tonalBg
                }
                addView(
                    TextView(this@HealthConnectBridgeActivity).apply {
                        text = badgeText
                        setTextColor(fg)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        background = roundedRect(bg, dp(10).toFloat())
                        setPadding(dp(10), dp(4), dp(10), dp(4))
                        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginEnd = dp(8)
                        }
                    },
                )
            }
            addView(
                TextView(this@HealthConnectBridgeActivity).apply {
                    text = "›"
                    setTextColor(p.textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                },
            )
            setOnClickListener { onClick() }
        }

    private data class Palette(
        val isDark: Boolean,
        val pageBg: Int,
        val cardBg: Int,
        val divider: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val accent: Int,
        val bannerBg: Int,
        val tonalBg: Int,
        val tonalFg: Int,
        val okBg: Int,
        val okFg: Int,
        val warnBg: Int,
        val warnFg: Int,
    )

    private fun palette(): Palette {
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return if (dark) {
            Palette(
                isDark = true,
                pageBg = 0xFF000000.toInt(),
                cardBg = 0xFF1C1C1E.toInt(),
                divider = 0x18FFFFFF,
                textPrimary = 0xFFF2F3F5.toInt(),
                textSecondary = 0xFF8E929B.toInt(),
                accent = 0xFF478BFF.toInt(),
                bannerBg = 0x24478BFF,
                tonalBg = 0xFF2A2C30.toInt(),
                tonalFg = 0xFFF2F3F5.toInt(),
                okBg = 0x262E7D32,
                okFg = 0xFF81C784.toInt(),
                warnBg = 0x26D93025,
                warnFg = 0xFFFF8A80.toInt(),
            )
        } else {
            Palette(
                isDark = false,
                pageBg = 0xFFF5F6F8.toInt(),
                cardBg = 0xFFFFFFFF.toInt(),
                divider = 0x10000000,
                textPrimary = 0xFF111214.toInt(),
                textSecondary = 0xFF7A808A.toInt(),
                accent = 0xFF1677FF.toInt(),
                bannerBg = 0x141677FF,
                tonalBg = 0xFFE8ECF2.toInt(),
                tonalFg = 0xFF111214.toInt(),
                okBg = 0x182E7D32,
                okFg = 0xFF2E7D32.toInt(),
                warnBg = 0x18D93025,
                warnFg = 0xFFD93025.toInt(),
            )
        }
    }

    private fun roundedRect(color: Int, radius: Float) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(color)
        }

    private fun rippleRect(bgColor: Int, radius: Float, rippleColor: Int) =
        RippleDrawable(
            ColorStateList.valueOf(rippleColor),
            roundedRect(bgColor, radius),
            roundedRect(Color.WHITE, radius),
        )

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
