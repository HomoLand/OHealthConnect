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
    val verifiedVersions: List<String> = BridgeConstants.VERIFIED_VERSIONS,
)

internal object ModuleMetadata {
    const val GITHUB_REPO_URL = "https://github.com/HomoLand/OHealthConnect"
    const val GITHUB_RELEASES_URL = "$GITHUB_REPO_URL/releases"
    const val GITHUB_ISSUES_URL = "$GITHUB_REPO_URL/issues"
    const val GITHUB_LATEST_RELEASE_API = "https://api.github.com/repos/HomoLand/OHealthConnect/releases/latest"

    fun classifyHostCompatibility(
        installedVersionName: String?,
        targetVersion: String,
    ): HostCompatStatus = classifyHostCompatibility(installedVersionName, listOf(targetVersion))

    fun classifyHostCompatibility(
        installedVersionName: String?,
        verifiedVersions: List<String> = BridgeConstants.VERIFIED_VERSIONS,
    ): HostCompatStatus {
        val installed = installedVersionName?.trim()?.takeIf { it.isNotEmpty() } ?: return HostCompatStatus.NOT_INSTALLED
        val normalized = verifiedVersions.map { it.trim() }.filter { it.isNotEmpty() }
        if (normalized.any { it == installed }) return HostCompatStatus.MATCHED
        val installedSeries = majorMinorOf(installed)
        if (installedSeries != null && normalized.any { majorMinorOf(it) == installedSeries }) {
            return HostCompatStatus.MINOR_DIFF
        }
        return HostCompatStatus.MISMATCH
    }

    private fun majorMinorOf(versionName: String): String? {
        val clean = versionName.substringBefore('_').trim()
        val parts = clean.split('.')
        return if (parts.size >= 2 &&
            parts[0].isNotEmpty() && parts[1].isNotEmpty() &&
            parts[0].all(Char::isDigit) && parts[1].all(Char::isDigit)
        ) {
            "${parts[0]}.${parts[1]}"
        } else {
            null
        }
    }

    fun formatVerifiedSummary(verifiedVersions: List<String> = BridgeConstants.VERIFIED_VERSIONS): String =
        verifiedVersions
            .map { it.substringBefore('_').trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(" / ")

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
            status = classifyHostCompatibility(installedName, BridgeConstants.VERIFIED_VERSIONS),
            verifiedVersions = BridgeConstants.VERIFIED_VERSIONS,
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
        val normalizedInstalled = hostInfo.installedVersionName?.trim()?.takeIf { it.isNotEmpty() }
        val hostInstalled = normalizedInstalled?.let { ver ->
            val codePart = hostInfo.installedVersionCode?.let { " ($it)" }.orEmpty()
            "$ver$codePart"
        } ?: "未安装"
        val compatLabel = when (hostInfo.status) {
            HostCompatStatus.MATCHED -> "已验证"
            HostCompatStatus.MINOR_DIFF -> "同系列动态适配"
            HostCompatStatus.MISMATCH -> "跨版本动态适配"
            HostCompatStatus.NOT_INSTALLED -> "未安装"
        }
        val verifiedSummary = formatVerifiedSummary(hostInfo.verifiedVersions)
            .ifEmpty { hostInfo.targetVersion.ifBlank { "无" } }
        return buildString {
            appendLine("模块版本: v$moduleVersionName ($versionSuffix)")
            appendLine("OPPO 健康: $hostInstalled [$compatLabel]")
            appendLine("已验证基线: $verifiedSummary（其余版本自动动态适配，默认 ${hostInfo.targetVersion}）")
            appendLine("系统版本: Android $androidRelease (API $sdkInt)")
            append("设备型号: $deviceModel")
        }
    }
}
