package io.github.homoland.ohealthconnect.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.homoland.ohealthconnect.BuildConfig
import io.github.homoland.ohealthconnect.R
import io.github.homoland.ohealthconnect.healthconnect.HealthConnectCompanionStore

class AboutActivity : Activity() {
    private lateinit var scrollView: ScrollView
    private lateinit var bodyContainer: LinearLayout
    private var lastRenderedHostInfo: HostVersionInfo? = null
    private var lastRenderedDark: Boolean? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val (scroll, content) = BridgePageUi.createSubPageScaffold(this, title = "关于")
        scrollView = scroll
        bodyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(bodyContainer, MATCH_PARENT, WRAP_CONTENT)
        renderBody(force = true)
    }

    override fun onResume() {
        super.onResume()
        BridgePageUi.applyExcludeFromRecents(this, HealthConnectCompanionStore.isExcludeFromRecents(this))
        renderBody(force = false)
    }

    private fun copyDiagnostics(hostInfo: HostVersionInfo) {
        val text = ModuleMetadata.buildDiagnosticText(
            moduleVersionName = BuildConfig.VERSION_NAME,
            moduleVersionCode = BuildConfig.VERSION_CODE,
            hostInfo = hostInfo,
            gitSha = BuildConfig.GIT_SHA,
        )
        val cm = getSystemService(ClipboardManager::class.java)
        val copied = cm != null && runCatching {
            cm.setPrimaryClip(ClipData.newPlainText("OHealth Connect 环境信息", text))
        }.isSuccess
        Toast.makeText(
            this,
            if (copied) "已复制环境信息" else "无法访问剪贴板",
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun renderBody(force: Boolean) {
        if (isFinishing || isDestroyed) return
        val p = BridgePageUi.palette(this)
        val hostInfo = ModuleMetadata.readHostVersionInfo(this)
        if (!force && lastRenderedHostInfo == hostInfo && lastRenderedDark == p.isDark) {
            return
        }
        val savedScrollY = if (lastRenderedHostInfo != null) scrollView.scrollY else 0
        lastRenderedHostInfo = hostInfo
        lastRenderedDark = p.isDark
        bodyContainer.removeAllViews()

        val heroCard = BridgePageUi.cardContainer(this, p).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = BridgePageUi.dp(this@AboutActivity, 20)
            setPadding(pad, pad, pad, pad)
        }
        val iconSize = BridgePageUi.dp(this, 56)
        heroCard.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_scale_modern)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            },
        )
        heroCard.addView(
            TextView(this).apply {
                text = "OHealth Connect"
                gravity = Gravity.CENTER
                setTextColor(p.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = BridgePageUi.dp(this@AboutActivity, 12)
                }
            },
        )
        heroCard.addView(
            TextView(this).apply {
                text = ModuleMetadata.formatAboutVersionLine(
                    versionName = BuildConfig.VERSION_NAME,
                    versionCode = BuildConfig.VERSION_CODE,
                    gitSha = BuildConfig.GIT_SHA,
                )
                gravity = Gravity.CENTER
                setTextColor(p.textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = BridgePageUi.dp(this@AboutActivity, 4)
                }
            },
        )
        bodyContainer.addView(heroCard)

        bodyContainer.addView(BridgePageUi.sectionHeader(this, "运行环境", "", p, topMarginDp = 22))
        val envCard = BridgePageUi.cardContainer(this, p)
        val (hostBadge, hostTone) = when (hostInfo.status) {
            HostCompatStatus.MATCHED -> "已验证" to BadgeTone.OK
            HostCompatStatus.MINOR_DIFF -> "同系适配" to BadgeTone.OK
            HostCompatStatus.MISMATCH -> "未验证" to BadgeTone.WARN
            HostCompatStatus.NOT_INSTALLED -> "未安装" to BadgeTone.WARN
        }
        val installedLabel = hostInfo.installedVersionName?.trim()?.takeIf { it.isNotEmpty() } ?: "未安装"
        val verifiedSummary = ModuleMetadata.formatVerifiedSummary(hostInfo.verifiedVersions)
            .ifEmpty { hostInfo.targetVersion.ifBlank { "无" } }
        val hostSubtitle = buildString {
            append("已安装：$installedLabel")
            append('\n')
            append("已验证：$verifiedSummary")
        }
        envCard.addView(
            BridgePageUi.settingRow(
                context = this,
                title = "OPPO 健康版本",
                subtitle = hostSubtitle,
                p = p,
                badgeText = hostBadge,
                badgeTone = hostTone,
                showChevron = false,
            ),
        )
        envCard.addView(BridgePageUi.hairlineDivider(this, p))
        envCard.addView(
            BridgePageUi.settingRow(
                context = this,
                title = "系统环境",
                subtitle = "Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT} · ${Build.MODEL}",
                p = p,
                showChevron = false,
            ),
        )
        envCard.addView(BridgePageUi.hairlineDivider(this, p))
        envCard.addView(
            BridgePageUi.settingRow(
                context = this,
                title = "复制环境信息",
                subtitle = "复制模块、宿主与系统版本，便于问题反馈",
                p = p,
            ) {
                copyDiagnostics(hostInfo)
            },
        )
        bodyContainer.addView(envCard)

        bodyContainer.addView(BridgePageUi.sectionHeader(this, "开源项目", "", p, topMarginDp = 22))
        val projectCard = BridgePageUi.cardContainer(this, p)
        projectCard.addView(
            BridgePageUi.settingRow(
                context = this,
                title = "GitHub 仓库",
                subtitle = "HomoLand/OHealthConnect",
                p = p,
            ) {
                BridgePageUi.openUrl(this, ModuleMetadata.GITHUB_REPO_URL)
            },
        )
        projectCard.addView(BridgePageUi.hairlineDivider(this, p))
        projectCard.addView(
            BridgePageUi.settingRow(
                context = this,
                title = "问题反馈",
                subtitle = "前往 GitHub Issues 提交缺陷或建议",
                p = p,
            ) {
                BridgePageUi.openUrl(this, ModuleMetadata.GITHUB_ISSUES_URL)
            },
        )
        bodyContainer.addView(projectCard)
        if (savedScrollY > 0) {
            scrollView.post {
                if (!isFinishing && !isDestroyed) {
                    scrollView.scrollTo(0, savedScrollY)
                }
            }
        }
    }
}
