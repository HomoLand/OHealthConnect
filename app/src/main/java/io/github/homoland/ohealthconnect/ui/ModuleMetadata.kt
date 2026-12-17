package io.github.homoland.ohealthconnect.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.homoland.ohealthconnect.BridgeConstants

internal enum class HostCompatStatus {
    MATCHED,
    MINOR_DIFF,
    MISMATCH,
    NOT_INSTALLED,
}

internal data class HostVersionInfo(
    val installedVersionName: String?,
    val installedVersionCode: Long?,
    val targetVersion: String,
    val status: HostCompatStatus,
)

internal object ModuleMetadata {
    const val GITHUB_REPO_URL = "https://github.com/HomoLand/OHealthConnect"
    const val GITHUB_RELEASES_URL = "$GITHUB_REPO_URL/releases"
    const val GITHUB_ISSUES_URL = "$GITHUB_REPO_URL/issues"
    const val GITHUB_LATEST_RELEASE_API = "https://api.github.com/repos/HomoLand/OHealthConnect/releases/latest"

    fun classifyHostCompatibility(
        installedVersionName: String?,
        targetVersion: String = BridgeConstants.TARGET_VERSION,
    ): HostCompatStatus {
        val installed = installedVersionName?.trim()?.takeIf { it.isNotEmpty() } ?: return HostCompatStatus.NOT_INSTALLED
        val target = targetVersion.trim()
        if (installed == target) return HostCompatStatus.MATCHED
        val installedMajor = installed.substringBefore('_').trim()
        val targetMajor = target.substringBefore('_').trim()
        if (installedMajor.isNotEmpty() && installedMajor == targetMajor) {
            return HostCompatStatus.MINOR_DIFF
        }
        return HostCompatStatus.MISMATCH
    }

    fun readHostVersionInfo(context: Context): HostVersionInfo {
        val pkgInfo = runCatching {
            context.packageManager.getPackageInfo(
                BridgeConstants.TARGET_PACKAGE,
                PackageManager.PackageInfoFlags.of(0L),
            )
        }.getOrNull()
        val installedName = pkgInfo?.versionName?.trim()?.takeIf { it.isNotEmpty() }
        val installedCode = pkgInfo?.longVersionCode
        return HostVersionInfo(
            installedVersionName = installedName,
            installedVersionCode = installedCode,
            targetVersion = BridgeConstants.TARGET_VERSION,
            status = classifyHostCompatibility(installedName, BridgeConstants.TARGET_VERSION),
        )
    }

    private val COMPACT_DEV_CI_REGEX = Regex("^(\\d+\\.\\d+\\.\\d+-(?:.+\\.)?(?:dev|ci))\\..+$", RegexOption.IGNORE_CASE)

    fun compactVersionName(versionName: String): String {
        val trimmed = versionName.trim()
        return COMPACT_DEV_CI_REGEX.matchEntire(trimmed)?.groupValues?.get(1) ?: trimmed
    }

    fun formatAboutVersionLine(versionName: String, versionCode: Int, gitSha: String): String {
        val sha = gitSha.trim()
        return if (sha.isNotEmpty() && !versionName.contains(sha, ignoreCase = true)) {
            "v$versionName · $sha · Build $versionCode"
        } else {
            "v$versionName · Build $versionCode"
        }
    }

    fun buildDiagnosticText(
        moduleVersionName: String,
        moduleVersionCode: Int,
        hostInfo: HostVersionInfo,
        gitSha: String = "",
        androidRelease: String = Build.VERSION.RELEASE,
        sdkInt: Int = Build.VERSION.SDK_INT,
        deviceModel: String = Build.MODEL,
    ): String {
        val sha = gitSha.trim()
        val versionSuffix = if (sha.isNotEmpty() && !moduleVersionName.contains(sha, ignoreCase = true)) {
            "$moduleVersionCode, $sha"
        } else {
            "$moduleVersionCode"
        }
        val hostInstalled = hostInfo.installedVersionName?.let { ver ->
            val codePart = hostInfo.installedVersionCode?.let { " ($it)" }.orEmpty()
            "$ver$codePart"
        } ?: "未安装"
        val compatLabel = when (hostInfo.status) {
            HostCompatStatus.MATCHED -> "完全匹配"
            HostCompatStatus.MINOR_DIFF -> "主版本一致"
            HostCompatStatus.MISMATCH -> "版本不同"
            HostCompatStatus.NOT_INSTALLED -> "未安装"
        }
        return buildString {
            appendLine("模块版本: v$moduleVersionName ($versionSuffix)")
            appendLine("OPPO 健康: $hostInstalled [$compatLabel]")
            appendLine("适配基线: ${hostInfo.targetVersion}")
            appendLine("系统版本: Android $androidRelease (API $sdkInt)")
            append("设备型号: $deviceModel")
        }
    }
}
