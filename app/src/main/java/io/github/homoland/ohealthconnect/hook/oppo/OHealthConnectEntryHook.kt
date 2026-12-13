package io.github.homoland.ohealthconnect.hook.oppo

import android.content.ComponentName
import android.content.Intent
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.BuildConfig
import io.github.homoland.ohealthconnect.hook.XposedApi

/** Injects an `OHealth Connect` entry right above `Health Connect` in OPPO Health settings. */
internal object OHealthConnectEntryHook {
    const val TARGET_ANCHOR_KEY = "HEALTH_CONNECT"
    const val INJECTED_ENTRY_KEY = "OHEALTH_CONNECT"
    const val INJECTED_ENTRY_TITLE = "OHealth Connect"

    internal fun findInsertionIndex(keys: List<String?>): Int {
        if (INJECTED_ENTRY_KEY in keys) return -1
        return keys.indexOf(TARGET_ANCHOR_KEY)
    }

    fun install(cl: ClassLoader) {
        val sectionClass = XposedApi.findClass(cl, OppoHostContract.COUI_PREFERENCE_SECTION)
        val entryClass = XposedApi.findClass(cl, OppoHostContract.COUI_PREFERENCE_ENTRY)
        val fn0Class = cl.loadClass("kotlin.jvm.functions.Function0")
        val unitClass = cl.loadClass("kotlin.Unit")
        val hostUnit = unitClass.getField("INSTANCE").get(null)
        val entryCtor = entryClass.getConstructor(
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            Integer::class.java,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            fn0Class,
        )
        val onClickProxy = OppoReflect.newProxy(cl, fn0Class) { method, _ ->
            if (method.name == "invoke") {
                launchOHealthConnect()
                hostUnit
            } else {
                null
            }
        }

        XposedApi.hookBefore(sectionClass, "c") { chain ->
            runCatching {
                @Suppress("UNCHECKED_CAST")
                val entries = chain.args.getOrNull(1) as? ArrayList<Any?> ?: return@runCatching
                val keys = entries.map { item -> item?.let { OppoReflect.readFieldString(it, "a") } }
                val insertIdx = findInsertionIndex(keys)
                if (insertIdx < 0) return@runCatching
                val anchor = entries[insertIdx] ?: return@runCatching
                val anchorColor = OppoReflect.readField(anchor, "e") as? Int
                val anchorShowArrow = OppoReflect.readField(anchor, "f") as? Boolean ?: true
                val injected = entryCtor.newInstance(
                    INJECTED_ENTRY_KEY,
                    INJECTED_ENTRY_TITLE,
                    null,
                    null,
                    anchorColor,
                    anchorShowArrow,
                    false,
                    onClickProxy,
                )
                entries.add(insertIdx, injected)
            }.onFailure { err ->
                if (err is VirtualMachineError) throw err
                BridgeLog.e("OHealthConnectEntryHook inject failed", err)
            }
        }

        BridgeLog.i("OHealthConnectEntryHook installed (6.11.11)")
    }

    private fun launchOHealthConnect() {
        val context = OppoReflect.context() ?: return
        runCatching {
            val intent = Intent()
                .setComponent(
                    ComponentName(
                        BuildConfig.APPLICATION_ID,
                        "${BuildConfig.APPLICATION_ID}.healthconnect.HealthConnectBridgeActivity",
                    ),
                )
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
            context.startActivity(intent)
        }.onFailure { err ->
            BridgeLog.e("OHealthConnectEntryHook launch failed", err)
        }
    }
}
