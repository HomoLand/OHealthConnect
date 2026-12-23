package io.github.homoland.ohealthconnect.hook.oppo

import android.app.Application
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.hook.ftms.FtmsCatalogHook
import io.github.homoland.ohealthconnect.hook.ftms.FtmsPersistenceHook
import io.github.homoland.ohealthconnect.hook.ftms.FtmsScanFilterHook
import io.github.homoland.ohealthconnect.hook.ftms.FtmsTreadmillBridgeHook
import io.github.homoland.ohealthconnect.hook.ftms.watch.WatchHrBridge
import java.io.File

internal object HookProcessPolicy {
    enum class ProcessRole {
        MAIN,
        SPORT_DAEMON,
        TRANSPORT,
        AUXILIARY,
    }

    fun classify(processName: String?): ProcessRole = when {
        processName.isNullOrBlank() || processName == BridgeConstants.TARGET_PACKAGE -> ProcessRole.MAIN
        processName == "${BridgeConstants.TARGET_PACKAGE}:SportDaemonService" -> ProcessRole.SPORT_DAEMON
        processName == "${BridgeConstants.TARGET_PACKAGE}:transport" -> ProcessRole.TRANSPORT
        else -> ProcessRole.AUXILIARY
    }
}

object OppoHookInstaller {
    fun install(
        cl: ClassLoader,
        explicitProcessName: String? = null,
        apkPath: String? = null,
        cacheDir: File? = null,
    ) {
        val processName = explicitProcessName?.takeIf { it.isNotBlank() }
            ?: runCatching { Application.getProcessName() }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: readProcCmdline()
        val role = HookProcessPolicy.classify(processName)
        BridgeLog.i("process=${processName ?: "unknown"} role=${role.name}")
        if (role == HookProcessPolicy.ProcessRole.MAIN || role == HookProcessPolicy.ProcessRole.SPORT_DAEMON) {
            runCatching {
                HostContractResolver.initialize(
                    cl = cl,
                    apkPath = apkPath,
                    cacheDir = cacheDir,
                    skipDexScan = role == HookProcessPolicy.ProcessRole.SPORT_DAEMON,
                )
            }.onFailure {
                if (it is VirtualMachineError) throw it
                BridgeLog.e("host contract resolver failed; continuing with defaults", it)
            }
        }
        when (role) {
            HookProcessPolicy.ProcessRole.MAIN -> {
                install("lifecycle") { OppoAfuLifecycleHook.install(cl) }
                install("keep-alive") { BooheeKeepAliveHook.install(cl) }
                install("auto-measure") { AutoMeasureLauncher.install(cl) }
                install("routing") { ScaleRoutingHook.install(cl) }
                install("scan") { BooheeSearchHook.install(cl) }
                install("bind") { BooheeBindHook.install(cl) }
                install("measure") { BooheeMeasureHook.install(cl) }
                install("claim") { BooheeClaimHook.install(cl) }
                install("local-overlay") { BooheeDeviceOverlayHook.install(cl) }
                install("scale-display") { ScaleDisplayHook.install(cl) }
                install("scale-faq") { ScaleFaqHook.install(cl) }
                install("health-connect") { HealthConnectHook.install(cl) }
                install("ohealth-connect-entry") { OHealthConnectEntryHook.install(cl) }
                install("ftms-watch-hr") { WatchHrBridge.install(cl, receive = true, relay = false) }
                install("ftms-catalog") { FtmsCatalogHook.install(cl) }
                install("ftms-scan") { FtmsScanFilterHook.install(cl) }
                install("ftms-bridge") { FtmsTreadmillBridgeHook.install(cl) }
                install("ftms-persist") { FtmsPersistenceHook.install(cl) }
                if (HookInstallState.coreReady) {
                    install("catalog") { ProductCatalogHook.install(cl) }
                } else {
                    BridgeLog.e("core hooks incomplete; bridged scales will not be exposed")
                }
            }
            HookProcessPolicy.ProcessRole.SPORT_DAEMON -> {
                install("health-connect") { HealthConnectHook.install(cl) }
                install("ftms-watch-hr") { WatchHrBridge.install(cl, receive = false, relay = true) }
            }
            HookProcessPolicy.ProcessRole.TRANSPORT -> {
                install("ftms-watch-hr") { WatchHrBridge.install(cl, receive = false, relay = true) }
            }
            HookProcessPolicy.ProcessRole.AUXILIARY -> {
                BridgeLog.i("skipping hooks in auxiliary process: $processName")
            }
        }
    }

    private fun readProcCmdline(): String? = runCatching {
        java.io.File("/proc/self/cmdline").readText(Charsets.US_ASCII)
            .substringBefore('\u0000')
            .trim()
            .takeIf { it.isNotEmpty() }
    }.getOrNull()

    private inline fun install(name: String, block: () -> Unit) {
        runCatching(block).onFailure {
            if (it is VirtualMachineError) throw it
            BridgeLog.e("hook install failed: $name", it)
        }
    }
}
