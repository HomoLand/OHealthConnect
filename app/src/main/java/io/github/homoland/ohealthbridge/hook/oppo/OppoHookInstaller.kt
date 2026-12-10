package io.github.homoland.ohealthbridge.hook.oppo

import io.github.homoland.ohealthbridge.BridgeLog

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
