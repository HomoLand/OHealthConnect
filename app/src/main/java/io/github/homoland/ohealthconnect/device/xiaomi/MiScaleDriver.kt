package io.github.homoland.ohealthconnect.device.xiaomi

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Looper
import io.github.homoland.ohealthconnect.BridgeFormat
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.*
import io.github.homoland.ohealthconnect.hook.oppo.AutoMeasureLauncher
import java.util.Locale

internal class MiScaleDriver(override val model: String) : HistoryDeviceDriver {
    private val v2 get() = model == XiaomiModels.V2
    private val sessions = mutableMapOf<String, MiScaleGattSession>()
    private val passiveScans = mutableMapOf<String, () -> Unit>()
    private fun key(mac: String) = BridgeFormat.normalizeMacKey(mac)
    override fun hasSession(mac: String): Boolean {
        val k = key(mac)
        return sessions.containsKey(k) || passiveScans.containsKey(k)
    }

    override fun isConnected(mac: String): Boolean {
        val k = key(mac)
        return sessions[k]?.connected == true || passiveScans.containsKey(k)
    }

    override fun scan(context: Context, timeoutMs: Long, onDevice: (BridgeDevice) -> Unit, onTimeout: () -> Unit, onError: (Throwable) -> Unit): () -> Unit {
        var finished = false
        var stop: (() -> Unit)? = null
        stop = XiaomiBleScan().start(context, XiaomiBleScan.uuid(if (v2) 0x181b else 0x181d), null, timeoutMs, { scan, bytes ->
            val name = scan.scanRecord?.deviceName.orEmpty().uppercase(Locale.ROOT)
            val knownName = name.startsWith("MI_SCALE") || name.startsWith("MIBCS") || name.startsWith("MIBFS") || name == "MI SCALE2"
            if (!finished && knownName && MiScaleProtocol.parse(bytes, v2, System.currentTimeMillis() / 1000) != null) {
                finished = true; stop?.invoke()
                onDevice(BridgeDevice(scan.device.address, XiaomiModels.names.getValue(model), model))
            }
        }, { if (!finished) { finished = true; onTimeout() } }, { if (!finished) { finished = true; onError(it) } })
        return { finished = true; stop.invoke() }
    }
    override fun verifyForBind(context: Context, mac: String, onSuccess: () -> Unit, onError: (Throwable) -> Unit) =
        start(context, mac, MiScaleGattSession.Mode.BIND_VERIFY, onSuccess, {}, {}, {}, {}, onError)
    override fun measure(context: Context, mac: String, profile: UserProfile, onLiveWeight: (Double) -> Unit, onFinal: (MeasurementRecord) -> Unit, onHistory: (MeasurementRecord) -> Unit, onError: (Throwable) -> Unit) =
        start(context, mac, MiScaleGattSession.Mode.MEASURE, {}, onLiveWeight, onFinal, onHistory, {}, onError)
    override fun receiveHistory(context: Context, mac: String, profile: UserProfile, onHistory: (MeasurementRecord) -> Unit, onConnected: (Boolean) -> Unit, onError: (Throwable) -> Unit) {
        check(Looper.myLooper() == Looper.getMainLooper())
        disconnect(mac)
        val k = key(mac)
        var active = true
        val stop = XiaomiBleScan().start(
            context,
            XiaomiBleScan.uuid(if (v2) 0x181b else 0x181d),
            mac,
            PASSIVE_SCAN_WINDOW_MS,
            { _, bytes ->
                if (!active) return@start
                val reading = MiScaleProtocol.parse(bytes, v2, System.currentTimeMillis() / 1000) ?: return@start
                if (!reading.removed && reading.record.weightKg > 0.0) {
                    AutoMeasureLauncher.triggerIfForeground(context, mac, model)
                }
            },
            {
                if (active) {
                    active = false
                    passiveScans.remove(k)
                    onConnected(false)
                }
            },
            { err ->
                if (active) {
                    active = false
                    passiveScans.remove(k)
                    onConnected(false)
                    onError(err)
                }
            },
        )
        passiveScans[k] = {
            active = false
            stop()
        }
        onConnected(true)
        BridgeLog.i("$model foreground step-on listener started")
    }
    @SuppressLint("MissingPermission")
    private fun start(context: Context, mac: String, mode: MiScaleGattSession.Mode, verified: () -> Unit, live: (Double) -> Unit, final: (MeasurementRecord) -> Unit, history: (MeasurementRecord) -> Unit, onConnected: (Boolean) -> Unit, failed: (Throwable) -> Unit) {
        disconnect(mac)
        try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: error("蓝牙不可用")
            check(adapter.isEnabled) { "请开启蓝牙" }
            val normalizedMac = BridgeFormat.normalizeMac(mac) ?: error("体脂秤 MAC 地址无效")
            lateinit var session: MiScaleGattSession
            session = MiScaleGattSession(context, adapter.getRemoteDevice(normalizedMac), v2, mode, verified, live, final, history, onConnected, failed) { sessions.remove(key(mac), session) }
            sessions[key(mac)] = session; session.connect()
        } catch (error: Exception) { failed(error) }
    }
    override fun disconnect(mac: String) {
        val k = key(mac)
        passiveScans.remove(k)?.invoke()
        sessions.remove(k)?.disconnect()
    }

    private companion object {
        const val PASSIVE_SCAN_WINDOW_MS = 10 * 60_000L
    }
}
