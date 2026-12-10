package io.github.homoland.ohealthconnect.healthconnect

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.hook.oppo.HealthConnectHook
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HealthConnectBridgeActivity : Activity() {
    companion object {
        private const val REQ_HC_PERMS = 1042
        private const val ACTION_HEALTH_HOME_SETTINGS = "android.health.connect.action.HEALTH_HOME_SETTINGS"
        private const val ACTION_MANAGE_HEALTH_PERMISSIONS = "android.health.connect.action.MANAGE_HEALTH_PERMISSIONS"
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
    )

    private lateinit var contentLayout: LinearLayout
    private val mainHandler = Handler(Looper.getMainLooper())
    private var syncStatus: SyncProgressSnapshot? = null
    private var activeRequestId: String? = null
    private var syncAckReceived: Boolean = false
    private var requestSeq: Int = 0
    private var statusReceiverRegistered: Boolean = false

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
            val incomingReqId = intent.getStringExtra(HealthConnectSyncStatus.EXTRA_REQUEST_ID)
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
                hostWritten = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_HOST_WRITTEN, 0),
                companionWritten = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_COMPANION_WRITTEN, 0),
                hrvCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_HRV_COUNT, 0),
                scaleHostCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_SCALE_HOST_COUNT, 0),
                spo2Count = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_SPO2_COUNT, 0),
                hrCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_HR_COUNT, 0),
                distanceCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_DISTANCE_COUNT, 0),
                scaleCompanionCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_SCALE_COMPANION_COUNT, 0),
                skinTempCount = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_SKIN_TEMP_COUNT, 0),
                failedStages = intent.getIntExtra(HealthConnectSyncStatus.EXTRA_FAILED_STAGES, 0),
                errorMessage = intent.getStringExtra(HealthConnectSyncStatus.EXTRA_ERROR_MESSAGE),
            )
            if (activeRequestId != null && incomingReqId != activeRequestId) return

            mainHandler.removeCallbacks(ackTimeoutRunnable)
            syncAckReceived = true
            syncStatus = snapshot
            if (snapshot.isRunning) {
                mainHandler.removeCallbacks(stallTimeoutRunnable)
                mainHandler.postDelayed(stallTimeoutRunnable, 45_000L)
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
        render()
    }

    override fun onStart() {
        super.onStart()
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
    }

    override fun onStop() {
        mainHandler.removeCallbacks(ackTimeoutRunnable)
        mainHandler.removeCallbacks(stallTimeoutRunnable)
        if (statusReceiverRegistered) {
            runCatching { unregisterReceiver(syncStatusReceiver) }
            statusReceiverRegistered = false
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        HealthConnectCompanionWriter.flushAsync(this) { summary ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    if (summary.insertedCount > 0 && syncStatus == null) {
                        syncStatus = SyncProgressSnapshot(
                            state = HealthConnectSyncStatus.STATE_DONE,
                            companionWritten = summary.insertedCount,
                            stageLabel = "同步完成",
                        )
                    }
                    render()
                }
            }
        }
        if (hasAnyCompanionPermission() && syncStatus?.isRunning != true) {
            requestHostSync(showFeedback = false)
        }
        render()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_HC_PERMS) {
            HealthConnectCompanionWriter.flushAsync(this) { summary ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        if (summary.insertedCount > 0 && syncStatus == null) {
                            syncStatus = SyncProgressSnapshot(
                                state = HealthConnectSyncStatus.STATE_DONE,
                                companionWritten = summary.insertedCount,
                                stageLabel = "同步完成",
                            )
                        }
                        render()
                    }
                }
            }
            if (hasAnyCompanionPermission() && syncStatus?.isRunning != true) {
                requestHostSync(showFeedback = false)
            }
            render()
        }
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

    private fun requestHostSync(showFeedback: Boolean, fullBackfill: Boolean = false) {
        if (Build.VERSION.SDK_INT < 34) return
        if (showFeedback && syncStatus?.isRunning == true) return

        val requestId = "${System.currentTimeMillis()}-${++requestSeq}"
        runCatching {
            sendBroadcast(
                Intent(HealthConnectHook.ACTION_REQUEST_HC_SYNC)
                    .setPackage(BridgeConstants.TARGET_PACKAGE)
                    .putExtra(HealthConnectHook.EXTRA_FULL_BACKFILL, fullBackfill)
                    .putExtra(HealthConnectHook.EXTRA_REQUEST_ID, requestId)
                    .putExtra(HealthConnectHook.EXTRA_EMIT_STATUS, showFeedback),
            )
        }
        if (showFeedback) {
            mainHandler.removeCallbacks(ackTimeoutRunnable)
            mainHandler.removeCallbacks(stallTimeoutRunnable)
            activeRequestId = requestId
            syncAckReceived = false
            syncStatus = SyncProgressSnapshot.connecting(fullBackfill)
            render()
            mainHandler.postDelayed(ackTimeoutRunnable, 3500L)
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
                        requestPermissions(ungranted.map { it.permission }.toTypedArray(), REQ_HC_PERMS)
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

            contentLayout.addView(sectionHeader("相关设置", "", p, topMarginDp = 22))
            val settingsCard = cardContainer(p)
            val batteryIgnored = isIgnoringBatteryOptimizations()
            settingsCard.addView(
                settingRow(
                    title = "允许后台运行",
                    subtitle = if (batteryIgnored) "已允许忽略电池优化，点击可查看应用详情" else "直接申请忽略电池优化，便于后台自动同步",
                    p = p,
                    badgeText = if (batteryIgnored) "已允许" else "未允许",
                    badgeOk = batteryIgnored,
                ) {
                    requestIgnoreBatteryOptimizations()
                },
            )
            settingsCard.addView(hairlineDivider(p))
            settingsCard.addView(
                settingRow(
                    title = "同步历史数据",
                    subtitle = "重新同步近 30 天 HRV、血氧、体脂秤与腕温数据",
                    p = p,
                ) {
                    if (!isSyncing) requestHostSync(showFeedback = true, fullBackfill = true)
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
            contentLayout.addView(settingsCard)
        }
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

    private fun settingRow(
        title: String,
        subtitle: String,
        p: Palette,
        badgeText: String? = null,
        badgeOk: Boolean = false,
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
                addView(
                    TextView(this@HealthConnectBridgeActivity).apply {
                        text = badgeText
                        setTextColor(if (badgeOk) p.okFg else p.warnFg)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        background = roundedRect(if (badgeOk) p.okBg else p.warnBg, dp(10).toFloat())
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
