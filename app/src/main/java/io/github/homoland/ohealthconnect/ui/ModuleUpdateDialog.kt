package io.github.homoland.ohealthconnect.ui

import android.app.Activity
import android.app.AlertDialog
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.homoland.ohealthconnect.BuildConfig
import io.github.homoland.ohealthconnect.ui.ModuleUpdateChecker.UpdateCheckOutcome
import io.github.homoland.ohealthconnect.ui.ModuleUpdateChecker.UpdateCompareResult

internal object ModuleUpdateDialog {
    fun show(
        activity: Activity,
        outcome: UpdateCheckOutcome,
        onDismiss: () -> Unit = {},
    ): AlertDialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val builder = AlertDialog.Builder(activity)
        val dialogContext = builder.context
        val p = BridgePageUi.palette(dialogContext)

        when (outcome) {
            is UpdateCheckOutcome.Error -> {
                val dialog = builder
                    .setTitle("检查更新失败")
                    .setMessage(outcome.message)
                    .setPositiveButton("前往发布页") { _, _ ->
                        BridgePageUi.openUrl(activity, ModuleMetadata.GITHUB_RELEASES_URL)
                    }
                    .setNegativeButton("关闭", null)
                    .create()
                dialog.setOnDismissListener { onDismiss() }
                dialog.show()
                return dialog
            }
            is UpdateCheckOutcome.Success -> {
                val release = outcome.release
                val hasDownload = outcome.compare == UpdateCompareResult.UPDATE_AVAILABLE ||
                    outcome.compare == UpdateCompareResult.DEV_BUILD_OLDER
                val title = when (outcome.compare) {
                    UpdateCompareResult.UPDATE_AVAILABLE -> "发现新版本 v${release.versionName}"
                    UpdateCompareResult.DEV_BUILD_OLDER -> "版本信息 v${release.versionName}"
                    UpdateCompareResult.UP_TO_DATE -> "已是最新版本"
                    UpdateCompareResult.UNKNOWN -> "最新版本 v${release.versionName}"
                }

                val summary = buildString {
                    appendLine("当前版本：v${BuildConfig.VERSION_NAME}")
                    appendLine("最新版本：v${release.versionName}")
                    if (outcome.compare == UpdateCompareResult.DEV_BUILD_OLDER) {
                        appendLine("当前为开发或测试构建，可手动升级至最新正式版。")
                    }
                    release.publishedAt?.take(10)?.let { dateStr ->
                        appendLine("发布日期：$dateStr")
                    }
                    appendLine()
                    val notes = ModuleUpdateChecker.formatReleaseNotes(release.notes)
                    append(if (notes.isNotEmpty()) notes else "暂无更新说明")
                }

                val container = LinearLayout(dialogContext).apply {
                    orientation = LinearLayout.VERTICAL
                    val padH = BridgePageUi.dp(dialogContext, 20)
                    val padV = BridgePageUi.dp(dialogContext, 12)
                    setPadding(padH, padV, padH, BridgePageUi.dp(dialogContext, 4))
                }
                val scroll = ScrollView(dialogContext).apply {
                    isVerticalScrollBarEnabled = true
                }
                val bodyView = TextView(dialogContext).apply {
                    text = summary
                    setTextColor(p.textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setLineSpacing(0f, 1.25f)
                    setTextIsSelectable(true)
                }
                scroll.addView(bodyView)
                container.addView(scroll)

                builder.setTitle(title).setView(container)
                if (hasDownload) {
                    builder
                        .setPositiveButton("下载 APK") { _, _ ->
                            BridgePageUi.openUrl(activity, release.apkDownloadUrl ?: release.htmlUrl)
                        }
                        .setNeutralButton("打开发布页") { _, _ ->
                            BridgePageUi.openUrl(activity, release.htmlUrl)
                        }
                        .setNegativeButton("稍后", null)
                } else {
                    builder
                        .setPositiveButton("确定", null)
                        .setNeutralButton("查看发布页") { _, _ ->
                            BridgePageUi.openUrl(activity, release.htmlUrl)
                        }
                }
                val dialog = builder.create()
                dialog.setOnDismissListener { onDismiss() }
                dialog.show()
                return dialog
            }
        }
    }
}
