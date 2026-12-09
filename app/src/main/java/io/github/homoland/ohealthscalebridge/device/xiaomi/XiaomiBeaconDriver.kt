package io.github.homoland.ohealthscalebridge.device.xiaomi

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.homoland.ohealthscalebridge.BridgeLog
import io.github.homoland.ohealthscalebridge.device.*
import io.github.homoland.ohealthscalebridge.hook.oppo.AutoMeasureLauncher
import io.github.homoland.ohealthscalebridge.hook.oppo.OppoAccount
import io.github.homoland.ohealthscalebridge.store.HostCredentialCache
import io.github.homoland.ohealthscalebridge.xiaomi.MiHomeBridgeClient
import java.util.Locale

internal open class XiaomiBeaconDriver(override val model: String) : HistoryDeviceDriver {
    private class Session {
        var active = true
        var listening = false
        var cancelKey: (() -> Unit)? = null
        var cancelScan: (() -> Unit)? = null
        var key: ByteArray? = null
    }

    private class PassiveSession {
        var active = true
        var listening = false
        var cancelKey: (() -> Unit)? = null
        var cancelScan: (() -> Unit)? = null
        var key: ByteArray? = null
    }

    private class PendingHandoff(
        var updatedAtMs: Long,
        var s200Record: MeasurementRecord? = null,
        val s400Parts: MutableList<Pair<MiBeaconProtocol.S400Part, Long>> = mutableListOf(),
    )

    private val sessions = mutableMapOf<String, Session>()
    private val passiveSessions = mutableMapOf<String, PassiveSession>()
    private val pendingHandoffs = mutableMapOf<String, PendingHandoff>()
    private fun normalized(mac: String) = mac.uppercase(Locale.ROOT)
    override fun hasSession(mac: String): Boolean {
        val k = normalized(mac)
        return sessions[k]?.active == true || passiveSessions[k]?.active == true
    }

    override fun isConnected(mac: String): Boolean {
        val k = normalized(mac)
        return sessions[k]?.listening == true || passiveSessions[k]?.listening == true
    }

    override fun scan(
        context: Context,
        timeoutMs: Long,
        onDevice: (BridgeDevice) -> Unit,
        onTimeout: () -> Unit,
        onError: (Throwable) -> Unit,
    ): () -> Unit = MiHomeBridgeClient.scan(context, model, onDevice, onTimeout, onError)

    override fun verifyForBind(context: Context, mac: String, onSuccess: () -> Unit, onError: (Throwable) -> Unit) =
        start(context, mac, true, onSuccess, {}, {}, onError)

    override fun measure(
        context: Context,
        mac: String,
        profile: UserProfile,
        onLiveWeight: (Double) -> Unit,
        onFinal: (MeasurementRecord) -> Unit,
        onHistory: (MeasurementRecord) -> Unit,
        onError: (Throwable) -> Unit,
    ) = start(context, mac, false, {}, onLiveWeight, onFinal, onError)

    private fun start(
        context: Context,
        mac: String,
        bind: Boolean,
        verified: () -> Unit,
        live: (Double) -> Unit,
        final: (MeasurementRecord) -> Unit,
        failed: (Throwable) -> Unit,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        disconnect(mac)
        val session = Session()
        sessions[normalized(mac)] = session
        fun fail(error: Throwable) {
            if (session.active) {
                disconnect(mac)
                failed(error)
            }
        }

        fun onKeyReady(key: ByteArray) {
            if (!session.active) {
                key.fill(0)
                return
            }
            session.key = key
            val flow = S400MeasurementFlow()
            val seen = linkedSetOf<Long>()
            val main = Handler(Looper.getMainLooper())
            val poll = object : Runnable {
                override fun run() {
                    if (!session.active) return
                    try {
                        flow.poll(SystemClock.elapsedRealtime(), System.currentTimeMillis() / 1000)?.let(final)
                    } catch (error: Exception) {
                        fail(error)
                        return
                    }
                    main.postDelayed(this, 250)
                }
            }
            main.post(poll)
            val cancel = XiaomiBleScan().start(
                context,
                XiaomiBleScan.MIBEACON,
                mac,
                if (bind) 30_000 else 120_000,
                { _, data ->
                    val frame = MiBeaconProtocol.decode(data, mac, key, model) ?: return@start
                    if (bind) {
                        disconnect(mac)
                        verified()
                        return@start
                    }
                    if (!seen.add(frame.counter)) return@start
                    if (seen.size > 64) seen.remove(seen.first())
                    val epoch = System.currentTimeMillis() / 1000
                    for (obj in frame.objects) {
                        when (model) {
                            XiaomiModels.S200 -> MiBeaconProtocol.s200(obj, epoch)?.let { live(it.weightKg); final(it) }
                            XiaomiModels.S800 -> MiBeaconProtocol.s800(obj, epoch)?.let { live(it.weightKg); final(it) }
                            else -> MiBeaconProtocol.s400(obj)?.let { part ->
                                part.weight?.let(live)
                                flow.receive(part, SystemClock.elapsedRealtime(), epoch)?.let(final)
                            }
                        }
                    }
                },
                {
                    fail(
                        IllegalStateException(
                            if (bind) "未收到可解密的体脂秤广播，请站上秤后重试；仍失败时请重新从米家读取凭证"
                            else "测量接收已超时，请重新开始",
                        ),
                    )
                },
                ::fail,
            )
            session.cancelScan = {
                cancel()
                main.removeCallbacks(poll)
                flow.reset()
            }
            session.listening = session.active
            if (!session.active) {
                session.cancelScan?.invoke()
                return
            }

            if (!bind) {
                val now = SystemClock.elapsedRealtime()
                val handoff = pendingHandoffs.remove(normalized(mac))
                if (handoff != null && now - handoff.updatedAtMs <= HANDOFF_TTL_MS) {
                    val epoch = System.currentTimeMillis() / 1000
                    val s200 = handoff.s200Record
                    if (model == XiaomiModels.S200 && s200 != null) {
                        main.post {
                            if (session.active) {
                                live(s200.weightKg)
                                final(s200)
                            }
                        }
                    } else if (handoff.s400Parts.isNotEmpty()) {
                        val freshParts = handoff.s400Parts
                            .filter { now - it.second <= HANDOFF_TTL_MS }
                            .map { it.first }
                        if (freshParts.isNotEmpty()) {
                            main.post {
                                if (!session.active) return@post
                                for (part in freshParts) {
                                    part.weight?.let(live)
                                    flow.receive(part, SystemClock.elapsedRealtime(), epoch)?.let(final)
                                }
                            }
                        }
                    }
                }
            }
        }

        val account = runCatching { OppoAccount.key(context.classLoader) }.getOrNull()
        val cachedKey = if (!bind && account != null) {
            runCatching { HostCredentialCache.getBeaconKey(context, account, mac, model) }.getOrNull()
        } else {
            null
        }
        if (cachedKey != null) {
            BridgeLog.i("$model using locally cached BeaconKey")
            onKeyReady(cachedKey)
            return
        }

        session.cancelKey = MiHomeBridgeClient.credential(
            context,
            mac,
            model,
            { key ->
                if (account != null) runCatching { HostCredentialCache.putBeaconKey(context, account, mac, model, key) }
                onKeyReady(key)
            },
            { error ->
                val fallback = account?.let { runCatching { HostCredentialCache.getBeaconKey(context, it, mac, model) }.getOrNull() }
                if (fallback != null) {
                    BridgeLog.i("$model recovered BeaconKey from local host cache")
                    onKeyReady(fallback)
                } else if (MiHomeBridgeClient.isProviderUnavailableError(error)) {
                    fail(IllegalStateException("系统拦截了桥接模块后台启动，请删除并重新添加此体脂秤，或在系统设置中允许 OHealth Scale Bridge 关联启动", error))
                } else {
                    fail(error)
                }
            },
        )
    }

    override fun receiveHistory(
        context: Context,
        mac: String,
        profile: UserProfile,
        onHistory: (MeasurementRecord) -> Unit,
        onConnected: (Boolean) -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        stopPassive(mac)
        val keyMac = normalized(mac)
        val passive = PassiveSession()
        passiveSessions[keyMac] = passive

        fun onKeyReady(key: ByteArray) {
            if (!passive.active) {
                key.fill(0)
                return
            }
            passive.key = key
            val seen = linkedSetOf<Long>()
            val cancel = XiaomiBleScan().start(
                context,
                XiaomiBleScan.MIBEACON,
                mac,
                PASSIVE_SCAN_WINDOW_MS,
                { _, data ->
                    val frame = MiBeaconProtocol.decode(data, mac, key, model) ?: return@start
                    if (!seen.add(frame.counter)) return@start
                    if (seen.size > 64) seen.remove(seen.first())
                    val now = SystemClock.elapsedRealtime()
                    val epoch = System.currentTimeMillis() / 1000
                    var triggered = false
                    for (obj in frame.objects) {
                        when (model) {
                            XiaomiModels.S200 -> MiBeaconProtocol.s200(obj, epoch)?.let { rec ->
                                pendingHandoffs[keyMac] = PendingHandoff(now, s200Record = rec)
                                triggered = true
                            }
                            else -> MiBeaconProtocol.s400(obj)?.let { part ->
                                if (part.weight != null || part.resistance != null) {
                                    val entry = pendingHandoffs.getOrPut(keyMac) { PendingHandoff(now) }
                                    entry.updatedAtMs = now
                                    entry.s400Parts.removeAll { now - it.second > HANDOFF_TTL_MS }
                                    entry.s400Parts += part to now
                                    triggered = true
                                }
                            }
                        }
                    }
                    if (triggered && passive.active) {
                        AutoMeasureLauncher.triggerIfForeground(context, mac, model)
                    }
                },
                {
                    if (passive.active) {
                        passive.listening = false
                        onConnected(false)
                    }
                },
                { err ->
                    if (passive.active) {
                        stopPassive(mac)
                        onConnected(false)
                        onError(err)
                    }
                },
            )
            passive.cancelScan = cancel
            passive.listening = passive.active
            if (passive.active) onConnected(true) else cancel()
        }

        val account = runCatching { OppoAccount.key(context.classLoader) }.getOrNull()
        val cachedKey = account?.let {
            runCatching { HostCredentialCache.getBeaconKey(context, it, mac, model) }.getOrNull()
        }
        if (cachedKey != null) {
            BridgeLog.i("$model foreground listener using locally cached BeaconKey")
            onKeyReady(cachedKey)
            return
        }

        passive.cancelKey = MiHomeBridgeClient.credential(
            context,
            mac,
            model,
            { key ->
                if (account != null) runCatching { HostCredentialCache.putBeaconKey(context, account, mac, model, key) }
                onKeyReady(key)
            },
            { error ->
                if (passive.active) {
                    stopPassive(mac)
                    onConnected(false)
                    onError(error)
                }
            },
        )
    }

    private fun stopPassive(mac: String) {
        val session = passiveSessions.remove(normalized(mac)) ?: return
        session.active = false
        session.listening = false
        session.cancelKey?.invoke()
        session.cancelScan?.invoke()
        session.key?.fill(0)
        session.key = null
    }

    override fun disconnect(mac: String) {
        stopPassive(mac)
        val session = sessions.remove(normalized(mac)) ?: return
        session.active = false
        session.listening = false
        session.cancelKey?.invoke()
        session.cancelScan?.invoke()
        session.key?.fill(0)
        session.key = null
    }

    private companion object {
        const val PASSIVE_SCAN_WINDOW_MS = 10 * 60_000L
        const val HANDOFF_TTL_MS = 8_000L
    }
}
