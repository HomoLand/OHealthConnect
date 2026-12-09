package io.github.homoland.ohealthscalebridge

import android.util.Log
import io.github.homoland.ohealthscalebridge.hook.XposedApi

object BridgeLog {
    fun i(message: String) {
        val module = XposedApi.module
        if (module != null) {
            module.log(Log.INFO, BridgeConstants.LOG_TAG, message)
        } else {
            Log.i(BridgeConstants.LOG_TAG, message)
        }
    }

    fun e(message: String, error: Throwable? = null) {
        val module = XposedApi.module
        if (module != null) {
            if (error != null) {
                module.log(Log.ERROR, BridgeConstants.LOG_TAG, message, error)
            } else {
                module.log(Log.ERROR, BridgeConstants.LOG_TAG, message)
            }
        } else {
            if (error != null) Log.e(BridgeConstants.LOG_TAG, message, error)
            else Log.e(BridgeConstants.LOG_TAG, message)
        }
    }

    fun maskedMac(mac: String): String {
        val p = mac.split(':')
        return if (p.size == 6) "${p[0]}:${p[1]}:**:**:${p[4]}:${p[5]}" else "**:**:**:**:**:**"
    }
}
