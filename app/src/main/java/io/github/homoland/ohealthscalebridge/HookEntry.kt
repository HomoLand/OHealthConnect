package io.github.homoland.ohealthscalebridge

import io.github.homoland.ohealthscalebridge.hook.XposedApi
import io.github.homoland.ohealthscalebridge.hook.oppo.OppoHookInstaller
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

class HookEntry : XposedModule() {
    private var installed = false

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != BridgeConstants.TARGET_PACKAGE || installed) return
        installed = true
        XposedApi.module = this

        BridgeLog.i(
            "loading libxposed API ${apiVersion} entry for ${param.packageName} target=${BridgeConstants.TARGET_VERSION}",
        )
        runCatching {
            OppoHookInstaller.install(param.classLoader)
        }.onFailure {
            if (it is VirtualMachineError) throw it
            installed = false
            BridgeLog.e("failed to install OPPO Health hooks", it)
        }
    }
}
