package io.github.homoland.ohealthconnect.ui

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.homoland.ohealthconnect.healthconnect.HealthConnectCompanionStore

internal data class Palette(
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

internal enum class BadgeTone {
    OK,
    WARN,
    ACCENT,
    NEUTRAL,
}

internal object BridgePageUi {
    fun palette(context: Context): Palette {
        val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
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
                textSecondary = 0xFF5F6670.toInt(),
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

    fun dp(context: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()

    fun applySystemBarsAppearance(activity: Activity, dark: Boolean) {
        val controller = activity.window.insetsController ?: return
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        controller.setSystemBarsAppearance(if (dark) 0 else mask, mask)
    }

    fun applyExcludeFromRecents(activity: Activity, exclude: Boolean) {
        runCatching {
            val am = activity.getSystemService(ActivityManager::class.java) ?: return
            val targetTask = am.appTasks.firstOrNull {
                runCatching { it.taskInfo.taskId == activity.taskId }.getOrDefault(false)
            } ?: return
            targetTask.setExcludeFromRecents(exclude)
        }
    }

    fun roundedRect(color: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(color)
        }

    fun rippleRect(bgColor: Int, radius: Float, rippleColor: Int): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(rippleColor),
            roundedRect(bgColor, radius),
            roundedRect(Color.WHITE, radius),
        )

    fun cardContainer(context: Context, p: Palette): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            background = roundedRect(p.cardBg, dp(context, 18).toFloat())
            clipToOutline = true
        }

    fun hairlineDivider(context: Context, p: Palette): View =
        View(context).apply {
            setBackgroundColor(p.divider)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 1).apply {
                marginStart = dp(context, 16)
            }
        }

    fun sectionHeader(
        context: Context,
        title: String,
        trailing: String,
        p: Palette,
        topMarginDp: Int = 0,
    ): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 4), dp(context, topMarginDp), dp(context, 4), dp(context, 8))
            addView(
                TextView(context).apply {
                    text = title
                    setTextColor(p.textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                },
            )
            if (trailing.isNotEmpty()) {
                addView(
                    TextView(context).apply {
                        text = trailing
                        setTextColor(p.textSecondary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    },
                )
            }
        }

    fun badgeColors(tone: BadgeTone, p: Palette): Pair<Int, Int> =
        when (tone) {
            BadgeTone.OK -> p.okFg to p.okBg
            BadgeTone.WARN -> p.warnFg to p.warnBg
            BadgeTone.ACCENT -> p.accent to p.bannerBg
            BadgeTone.NEUTRAL -> p.textSecondary to p.tonalBg
        }

    fun settingRow(
        context: Context,
        title: String,
        subtitle: String?,
        p: Palette,
        badgeText: String? = null,
        badgeTone: BadgeTone = BadgeTone.NEUTRAL,
        showChevron: Boolean? = null,
        onClick: (() -> Unit)? = null,
    ): LinearLayout =
        LinearLayout(context).apply {
            val effectiveChevron = showChevron ?: (onClick != null)
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = if (onClick != null) {
                rippleRect(p.cardBg, 0f, p.divider)
            } else {
                roundedRect(p.cardBg, 0f)
            }
            setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14))
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                    marginEnd = if (badgeText != null || effectiveChevron) dp(context, 12) else 0
                }
            }
            textCol.addView(
                TextView(context).apply {
                    text = title
                    setTextColor(p.textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                },
            )
            if (!subtitle.isNullOrBlank()) {
                textCol.addView(
                    TextView(context).apply {
                        text = subtitle
                        setTextColor(p.textSecondary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setPadding(0, dp(context, 3), 0, 0)
                        setLineSpacing(0f, 1.2f)
                    },
                )
            }
            addView(textCol)
            if (badgeText != null) {
                val (fg, bg) = badgeColors(badgeTone, p)
                addView(
                    TextView(context).apply {
                        text = badgeText
                        setTextColor(fg)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        background = roundedRect(bg, dp(context, 10).toFloat())
                        setPadding(dp(context, 10), dp(context, 4), dp(context, 10), dp(context, 4))
                        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            if (effectiveChevron) marginEnd = dp(context, 8)
                        }
                    },
                )
            }
            if (effectiveChevron) {
                addView(
                    TextView(context).apply {
                        text = "›"
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        setTextColor(p.textSecondary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    },
                )
            }
            if (onClick != null) {
                setOnClickListener { onClick() }
            }
        }

    fun applyEdgeToEdgeInsets(
        view: View,
        horizontalDp: Int = 16,
        topDp: Int,
        bottomDp: Int = 24,
    ) {
        view.setOnApplyWindowInsetsListener { target, insets ->
            val safeInsets = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            val baseHorizontal = dp(target.context, horizontalDp)
            target.setPadding(
                baseHorizontal + safeInsets.left,
                dp(target.context, topDp) + safeInsets.top,
                baseHorizontal + safeInsets.right,
                dp(target.context, bottomDp) + safeInsets.bottom,
            )
            insets
        }
    }

    /** Creates the common secondary page scaffold with system-bar insets and a top back header. */
    fun createSubPageScaffold(
        activity: Activity,
        title: String,
        subtitle: String? = null,
    ): Pair<ScrollView, LinearLayout> {
        applyExcludeFromRecents(activity, HealthConnectCompanionStore.isExcludeFromRecents(activity))
        val p = palette(activity)
        val scroll = ScrollView(activity).apply {
            setBackgroundColor(p.pageBg)
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            applyEdgeToEdgeInsets(this, topDp = 12)
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(activity, if (subtitle.isNullOrBlank()) 16 else 8))
        }
        val backSize = dp(activity, 48)
        val backButton = TextView(activity).apply {
            text = "←"
            contentDescription = "返回"
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(p.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f)
            background = rippleRect(p.tonalBg, dp(activity, 24).toFloat(), p.divider)
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            }
            layoutParams = LinearLayout.LayoutParams(backSize, backSize).apply {
                marginEnd = dp(activity, 12)
            }
            setOnClickListener { activity.finish() }
        }
        topBar.addView(backButton)
        topBar.addView(
            TextView(activity).apply {
                text = title
                setTextColor(p.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            },
        )
        content.addView(topBar)

        if (!subtitle.isNullOrBlank()) {
            content.addView(
                TextView(activity).apply {
                    text = subtitle
                    setTextColor(p.textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(dp(activity, 4), 0, dp(activity, 4), dp(activity, 16))
                },
            )
        }

        scroll.addView(content, MATCH_PARENT, WRAP_CONTENT)
        activity.setContentView(scroll)
        applySystemBarsAppearance(activity, p.isDark)
        return scroll to content
    }

    fun isSafeExternalUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://")) return false
        val androidUri = runCatching { Uri.parse(trimmed) }.getOrNull()
        if (androidUri != null) {
            return androidUri.scheme == "https" && !androidUri.host.isNullOrBlank()
        }
        val jvmUri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return false
        return jvmUri.scheme == "https" && !jvmUri.host.isNullOrBlank()
    }

    fun openUrl(context: Context, url: String): Boolean {
        val trimmed = url.trim()
        if (!isSafeExternalUrl(trimmed)) {
            Toast.makeText(context, "无法打开链接", Toast.LENGTH_SHORT).show()
            return false
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.onFailure {
            Toast.makeText(context, "无法打开链接", Toast.LENGTH_SHORT).show()
        }.getOrDefault(false)
    }
}
