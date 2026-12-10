package io.github.homoland.ohealthconnect.hook.oppo

import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.hook.ftms.FtmsCatalogHook
import io.github.homoland.ohealthconnect.hook.ftms.FtmsPersistenceHook
import io.github.homoland.ohealthconnect.hook.ftms.FtmsScanFilterHook
import io.github.homoland.ohealthconnect.hook.ftms.FtmsTreadmillBridgeHook
import io.github.homoland.ohealthconnect.hook.ftms.watch.WatchHrBridge

object OppoHookInstaller {
    fun install(cl: ClassLoader) {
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
        install("ftms-watch-hr") { WatchHrBridge.install(cl) }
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

    private inline fun install(name: String, block: () -> Unit) {
        runCatching(block).onFailure {
            if (it is VirtualMachineError) throw it
            BridgeLog.e("hook install failed: $name", it)
        }
    }
}
