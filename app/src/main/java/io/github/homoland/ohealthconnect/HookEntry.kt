package io.github.homoland.ohealthconnect

import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.hook.oppo.OppoHookInstaller
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class HookEntry : XposedModule() {
    @Volatile
    private var moduleProcessName: String? = null
    private val installed = AtomicBoolean(false)

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        moduleProcessName = param.processName
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != BridgeConstants.TARGET_PACKAGE || !installed.compareAndSet(false, true)) return
        XposedApi.module = this

        BridgeLog.i(
            "loading libxposed API ${apiVersion} entry for ${param.packageName} " +
                "verified=${BridgeConstants.VERIFIED_VERSIONS.joinToString(",")}",
        )
        runCatching {
            val apkPath = param.applicationInfo?.sourceDir
            val cacheDir = param.applicationInfo?.dataDir?.let { File(it, "cache") }
            OppoHookInstaller.install(param.classLoader, moduleProcessName, apkPath, cacheDir)
        }.onFailure {
            if (it is VirtualMachineError) throw it
            installed.set(false)
            BridgeLog.e("failed to install OPPO Health hooks", it)
        }
    }
}
