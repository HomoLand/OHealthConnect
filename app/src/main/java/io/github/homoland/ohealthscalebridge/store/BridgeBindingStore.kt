package io.github.homoland.ohealthscalebridge.store

import android.content.Context
import io.github.homoland.ohealthscalebridge.device.DeviceRegistry
import java.util.Locale

/** Account-scoped model routing for bridged scales. */
object BridgeBindingStore {
    private const val PREFS = "ohealth_device_bridge"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun key(account: String) = "bridge_bound_v3_$account"

    fun normalize(mac: String): String = mac.uppercase(Locale.ROOT)

    fun devices(context: Context, account: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        prefs(context).getStringSet(key(account), emptySet()).orEmpty().forEach { entry ->
            val parts = entry.split('|')
            if (parts.size == 2) {
                val resolved = DeviceRegistry.byModel(parts[0]) ?: return@forEach
                result[normalize(parts[1])] = resolved.model
            }
        }
        return result
    }

    fun model(context: Context, account: String, mac: String?): String? =
        mac?.let { devices(context, account)[normalize(it)] }

    fun contains(context: Context, account: String, mac: String?): Boolean =
        model(context, account, mac) != null

    fun add(context: Context, account: String, mac: String, model: String) {
        val driver = requireNotNull(DeviceRegistry.byModel(model))
        val updated = devices(context, account).toMutableMap().apply {
            put(normalize(mac), driver.model)
        }
        prefs(context).edit()
            .putStringSet(key(account), updated.map { "${it.value}|${it.key}" }.toSet())
            .apply()
    }

    fun remove(context: Context, account: String, mac: String) {
        val updated = devices(context, account).toMutableMap().apply {
            remove(normalize(mac))
        }
        prefs(context).edit()
            .putStringSet(key(account), updated.map { "${it.value}|${it.key}" }.toSet())
            .apply()
    }
}
