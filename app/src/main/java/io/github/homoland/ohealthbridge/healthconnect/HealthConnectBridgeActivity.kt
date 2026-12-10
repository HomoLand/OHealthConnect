package io.github.homoland.ohealthbridge.healthconnect

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import android.widget.ScrollView
import android.widget.TextView
import io.github.homoland.ohealthbridge.BridgeConstants
import io.github.homoland.ohealthbridge.hook.oppo.HealthConnectHook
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
    private var lastWriteResult: String? = null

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

    override fun onResume() {
        super.onResume()
        HealthConnectCompanionWriter.flushAsync(this) { summary ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    if (summary.insertedCount > 0) {
                        lastWriteResult = "已补充写入 ${summary.insertedCount} 条记录"
                    }
                    render()
                }
            }
        }
        if (hasAnyCompanionPermission()) {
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
                        if (summary.insertedCount > 0) {
                            lastWriteResult = "已补充写入 ${summary.insertedCount} 条记录"
                        }
                        render()
                    }
                }
            }
            if (hasAnyCompanionPermission()) {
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

    private fun requestHostSync(showFeedback: Boolean) {
        if (Build.VERSION.SDK_INT < 34) return
        val baselineMs = HealthConnectCompanionStore.lastSyncTimeMs(this)
        runCatching {
            sendBroadcast(Intent(HealthConnectHook.ACTION_REQUEST_HC_SYNC).setPackage(BridgeConstants.TARGET_PACKAGE))
        }
        if (showFeedback) {
            lastWriteResult = "正在从 OPPO 健康同步..."
            render()
        }
        val checkRefresh = Runnable {
            if (isFinishing || isDestroyed) return@Runnable
            val updatedMs = HealthConnectCompanionStore.lastSyncTimeMs(this)
            if (updatedMs > baselineMs) {
                val count = HealthConnectCompanionStore.lastInsertedCount(this)
                lastWriteResult = "已同步写入 $count 条记录"
            } else if (showFeedback && lastWriteResult == "正在从 OPPO 健康同步...") {
                lastWriteResult = null
            }
            render()
        }
        window?.decorView?.postDelayed(checkRefresh, 1500L)
        window?.decorView?.postDelayed(checkRefresh, 3500L)
    }

    private fun render() {
        if (isFinishing || isDestroyed) return
        val p = palette()
        contentLayout.removeAllViews()

        contentLayout.addView(
            TextView(this).apply {
                text = "OHealth Bridge"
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

        lastWriteResult?.let { msg ->
            contentLayout.addView(
                TextView(this).apply {
                    text = msg
                    setTextColor(p.accent)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    background = roundedRect(p.bannerBg, dp(14).toFloat())
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        topMargin = dp(12)
                    }
                },
            )
        }

        if (Build.VERSION.SDK_INT >= 34) {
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
                    title = "立即同步",
                    bgColor = if (syncPrimary) p.accent else p.tonalBg,
                    fgColor = if (syncPrimary) Color.WHITE else p.tonalFg,
                    rippleColor = if (syncPrimary) 0x33FFFFFF else p.divider,
                    topMarginDp = if (ungranted.isNotEmpty()) 10 else 16,
                ) {
                    requestHostSync(showFeedback = true)
                },
            )

            contentLayout.addView(sectionHeader("相关设置", "", p, topMarginDp = 22))
            val settingsCard = cardContainer(p)
            settingsCard.addView(
                settingRow(
                    title = "应用详情与后台权限",
                    subtitle = "在耗电管理中允许后台活动，或打开本页自动同步",
                    p = p,
                ) {
                    runCatching {
                        startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
                        )
                    }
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

    private fun settingRow(title: String, subtitle: String, p: Palette, onClick: () -> Unit): LinearLayout =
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
