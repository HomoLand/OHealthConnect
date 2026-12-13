package io.github.homoland.ohealthconnect

import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.hook.oppo.OppoHookInstaller
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

class HookEntry : XposedModule() {
    @Volatile
    private var moduleProcessName: String? = null
    private var installed = false

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        moduleProcessName = param.processName
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != BridgeConstants.TARGET_PACKAGE || installed) return
        installed = true
        XposedApi.module = this

        BridgeLog.i(
            "loading libxposed API ${apiVersion} entry for ${param.packageName} target=${BridgeConstants.TARGET_VERSION}",
        )
        runCatching {
            OppoHookInstaller.install(param.classLoader, moduleProcessName)
        }.onFailure {
            if (it is VirtualMachineError) throw it
            installed = false
            BridgeLog.e("failed to install OPPO Health hooks", it)
        }
    }
}
