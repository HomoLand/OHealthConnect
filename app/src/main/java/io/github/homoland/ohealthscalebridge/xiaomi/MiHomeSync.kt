package io.github.homoland.ohealthscalebridge.xiaomi

import android.content.Context
import android.os.Bundle
import android.util.Log
import io.github.homoland.ohealthscalebridge.BridgeConstants
import io.github.homoland.ohealthscalebridge.device.xiaomi.AuthSource
import io.github.homoland.ohealthscalebridge.device.xiaomi.XiaomiModels
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal object MiHomeSync {
    enum class SourcePreference { AUTO, MI_FITNESS, MI_HOME }

    class DiscoveredDevice(val device: MiCloudDevice, val source: AuthSource)

    class Request(val id: String, val account: String, val model: String) {
        @Volatile var active = true
        @Volatile var state = "WAITING"
        @Volatile var message = "点击下方按钮授权 root 并读取绑定设备"
        @Volatile var sourcePreference: SourcePreference = SourcePreference.AUTO
        @Volatile var activeSource: AuthSource? = null
        @Volatile var identity: String? = null
        @Volatile var devices = emptyList<MiCloudDevice>()
        @Volatile var discovered = emptyList<DiscoveredDevice>()
        @Volatile var selected: MiCloudDevice? = null
        @Volatile var ecoCredential: EcoBleCredential? = null
        @Volatile var chipseaLibPath: String? = null
        @Volatile var beaconKey: ByteArray? = null
        @Volatile var busy = false
    }

    private val executor = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(1)).apply {
        allowCoreThreadTimeOut(true)
    }

    @Volatile
    private var current: Request? = null

    @Synchronized
    fun begin(account: String, model: String, id: String = UUID.randomUUID().toString()): Request {
        current?.let {
            it.active = false
            clearSecrets(it)
        }
        return Request(id, account, model).also { current = it }
    }

    fun find(id: String): Request? = current?.takeIf { it.id == id && it.active }

    fun cancel(id: String) {
        find(id)?.let {
            it.active = false
            it.state = "CANCELLED"
            it.message = "已取消读取"
            clearSecrets(it)
        }
    }

    fun clearSecrets(id: String) {
        current?.takeIf { it.id == id }?.let(::clearSecrets)
    }

    private fun clearSecrets(request: Request) {
        request.ecoCredential?.wipe()
        request.ecoCredential = null
        request.chipseaLibPath = null
        request.beaconKey?.fill(0)
        request.beaconKey = null
    }

    fun setSourcePreference(request: Request, preference: SourcePreference) {
        if (request.busy || !request.active) return
        request.sourcePreference = preference
        if (request.state == "LISTED" || request.state == "ERROR") {
            request.state = "WAITING"
            request.discovered = emptyList()
            request.devices = emptyList()
            request.activeSource = null
            request.message = "已切换来源，点击下方按钮开始读取"
        }
    }

    private fun candidateSources(model: String, preference: SourcePreference): List<AuthSource> {
        val supported = XiaomiModels.spec(model)?.supportedSources.orEmpty()
        if (supported.isEmpty()) return emptyList()
        return when (preference) {
            SourcePreference.AUTO -> supported
            SourcePreference.MI_FITNESS -> listOfNotNull(AuthSource.MI_FITNESS.takeIf { it in supported })
            SourcePreference.MI_HOME -> listOfNotNull(AuthSource.MI_HOME.takeIf { it in supported })
        }
    }

    fun list(context: Context, request: Request, done: () -> Unit) = work(request, done) {
        val spec = XiaomiModels.spec(request.model)
            ?: throw MiHomeFailure("UNSUPPORTED_MODEL", "不支持的体脂秤型号")
        val candidates = candidateSources(request.model, request.sourcePreference)
        if (candidates.isEmpty()) {
            throw MiHomeFailure("UNSUPPORTED_SOURCE", "当前体脂秤不支持所选数据来源")
        }

        val isAuto = request.sourcePreference == SourcePreference.AUTO && candidates.size > 1
        var firstFailure: MiHomeFailure? = null
        var succeededSources = 0

        for (source in candidates) {
            if (!request.active) return@work
            try {
                when (source) {
                    AuthSource.MI_FITNESS -> {
                        val list = if (request.model == XiaomiModels.MS3001) {
                            val ecoDevices = MiFitnessRootReader.readDevices(context, spec.ecoCloudModel!!)
                            try {
                                ecoDevices.map { MiCloudDevice(it.did, it.mac, it.name, XiaomiModels.MS3001) }
                            } finally {
                                ecoDevices.forEach { it.wipe() }
                            }
                        } else {
                            val beaconDevices = MiFitnessRootReader.readBeaconDevices(context, spec.cloudModels)
                            try {
                                beaconDevices.map { MiCloudDevice(it.did, it.mac, it.name, it.model) }
                            } finally {
                                beaconDevices.forEach { it.wipe() }
                            }
                        }
                        succeededSources++
                        if (list.isNotEmpty() || !isAuto) {
                            request.activeSource = AuthSource.MI_FITNESS
                            request.identity = MI_FITNESS_IDENTITY
                            request.devices = list
                            request.discovered = list.map { DiscoveredDevice(it, AuthSource.MI_FITNESS) }
                            request.state = "LISTED"
                            request.message = if (list.isEmpty()) {
                                "小米运动健康未找到该型号体脂秤，请先绑定并至少连接一次"
                            } else {
                                "已从小米运动健康发现 ${list.size} 台设备，请选择"
                            }
                            return@work
                        }
                    }

                    AuthSource.MI_HOME -> {
                        val session = MiHomeRootReader.read(context)
                        MiCredentialStore(context).invalidateIdentity(session.identity)
                        val list = MiCloudClient(session, cancelled = { !request.active })
                            .devices()
                            .filter { it.model == request.model }
                        succeededSources++
                        if (list.isNotEmpty() || !isAuto) {
                            request.activeSource = AuthSource.MI_HOME
                            request.identity = session.identity
                            request.devices = list
                            request.discovered = list.map { DiscoveredDevice(it, AuthSource.MI_HOME) }
                            request.state = "LISTED"
                            request.message = if (list.isEmpty()) {
                                "米家当前地区未找到该型号体脂秤，请确认已在米家绑定"
                            } else {
                                "已从米家发现 ${list.size} 台设备，请选择"
                            }
                            return@work
                        }
                    }

                    AuthSource.NONE -> Unit
                }
            } catch (error: MiHomeFailure) {
                Log.w(BridgeConstants.LOG_TAG, "MiHomeSync list failed on $source: code=${error.code}")
                if (!isAuto) throw error
                if (firstFailure == null) firstFailure = error
            }
        }

        if (succeededSources > 0) {
            request.activeSource = null
            request.devices = emptyList()
            request.discovered = emptyList()
            request.state = "LISTED"
            request.message = "在小米运动健康和米家中均未找到该型号体脂秤，请先在对应 App 中完成绑定"
        } else {
            throw firstFailure ?: MiHomeFailure("UNAVAILABLE", "未能从小米运动健康或米家读取设备")
        }
    }

    fun select(context: Context, request: Request, device: MiCloudDevice, done: () -> Unit) {
        val discovered = request.discovered.firstOrNull { it.device == device }
            ?: DiscoveredDevice(
                device,
                request.activeSource
                    ?: if (request.identity == MI_FITNESS_IDENTITY) AuthSource.MI_FITNESS else AuthSource.MI_HOME,
            )
        select(context, request, discovered, done)
    }

    fun select(context: Context, request: Request, item: DiscoveredDevice, done: () -> Unit) = work(request, done) {
        val device = item.device
        check(item in request.discovered || device in request.devices)
        val spec = XiaomiModels.spec(request.model)
            ?: throw MiHomeFailure("UNSUPPORTED_MODEL", "不支持的体脂秤型号")

        if (item.source == AuthSource.MI_FITNESS) {
            if (request.model == XiaomiModels.MS3001) {
                val verified = MiFitnessRootReader.readCredential(
                    context,
                    device.mac,
                    spec.ecoCloudModel!!,
                )
                if (!request.active) {
                    verified.wipe()
                    throw MiHomeFailure("CANCELLED", "已取消读取")
                }
                clearSecrets(request)
                request.ecoCredential = verified
                request.chipseaLibPath = MiFitnessRootReader.chipseaLibraryPath(context)
                request.selected = device
                request.state = "READY"
                request.message = "已获取并缓存本地蓝牙凭证，返回 OPPO 健康完成绑定"
                return@work
            }

            val beacon = MiFitnessRootReader.readBeaconKey(context, device.mac, spec.cloudModels)
            try {
                if (!request.active) throw MiHomeFailure("CANCELLED", "已取消读取")
                MiCredentialStore(context).put(
                    request.account,
                    MiCredential(device, beacon.beaconKey, MI_FITNESS_IDENTITY),
                )
                if (!request.active) {
                    MiCredentialStore(context).remove(request.account, device.mac)
                    return@work
                }
                clearSecrets(request)
                request.beaconKey = beacon.beaconKey.copyOf()
                request.selected = device
                request.state = "READY"
                request.message = "已从小米运动健康缓存本地密钥，返回 OPPO 健康后请站上体脂秤完成验证"
                return@work
            } finally {
                beacon.wipe()
            }
        }

        val session = MiHomeRootReader.read(context)
        MiCredentialStore(context).invalidateIdentity(session.identity)
        if (request.identity != session.identity) {
            throw MiHomeFailure("ACCOUNT_CHANGED", "米家账号或地区发生变化，请重新读取")
        }
        val client = MiCloudClient(session, cancelled = { !request.active })
        val actual = client.devices().firstOrNull {
            it.did == device.did && it.mac == device.mac && it.model == device.model
        } ?: throw MiHomeFailure("DEVICE_REMOVED", "设备已从米家移除，请重新读取")
        val key = try {
            client.beaconKey(actual)
        } catch (error: MiHomeFailure) {
            if (!XiaomiModels.requiresBeaconKey(actual.model) && error.code == "KEY_UNAVAILABLE") {
                ByteArray(16)
            } else {
                throw error
            }
        }
        try {
            MiCredentialStore(context).put(request.account, MiCredential(actual, key, session.identity))
            if (!request.active) {
                MiCredentialStore(context).remove(request.account, actual.mac)
                return@work
            }
            clearSecrets(request)
            if (key.size == 16 && XiaomiModels.requiresBeaconKey(actual.model)) {
                request.beaconKey = key.copyOf()
            }
            request.selected = actual
            request.state = "READY"
            request.message = when {
                actual.model == XiaomiModels.MS3001 -> "已从米家获取设备信息（云端同步模式），返回 OPPO 健康完成绑定"
                XiaomiModels.requiresBeaconKey(actual.model) -> "凭证已读取，返回 OPPO 健康后请站上体脂秤完成验证"
                else -> "凭证已读取，返回 OPPO 健康即可完成绑定"
            }
        } finally {
            key.fill(0)
        }
    }

    @Synchronized
    private fun work(request: Request, done: () -> Unit, block: () -> Unit) {
        if (request.busy || !request.active) return
        request.busy = true
        request.state = "RUNNING"
        request.message = when (request.sourcePreference) {
            SourcePreference.MI_FITNESS -> "正在读取小米运动健康本地数据库…"
            SourcePreference.MI_HOME -> "正在读取米家设备列表…"
            SourcePreference.AUTO -> "正在自动检测小米运动健康 / 米家设备…"
        }
        try {
            executor.execute {
                try {
                    if (request.active) block()
                } catch (error: MiHomeFailure) {
                    Log.e(BridgeConstants.LOG_TAG, "MiHomeSync failure: code=${error.code}")
                    if (request.active) {
                        request.state = "ERROR"
                        request.message = "${error.message ?: "读取失败"} [${error.code}]"
                    }
                } catch (error: Exception) {
                    Log.e(BridgeConstants.LOG_TAG, "MiHomeSync unexpected error: ${error.javaClass.simpleName}")
                    if (request.active) {
                        request.state = "ERROR"
                        request.message = "读取失败，请检查 root 授权、网络和客户端登录后重试"
                    }
                } finally {
                    request.busy = false
                    done()
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            request.busy = false
            request.state = "ERROR"
            request.message = "上一项读取尚未结束，请稍后重试"
            done()
        }
    }

    fun status(request: Request) = Bundle().apply {
        putString("state", request.state)
        putString("message", request.message)
        request.selected?.let {
            putString("mac", it.mac)
            putString("name", it.name)
            putString("model", it.model)
        }
        if (request.state == "READY") {
            request.ecoCredential?.let { eco ->
                putByteArray("ecoToken", eco.token.copyOf())
                eco.fallbackToken?.let { putByteArray("ecoFallbackToken", it.copyOf()) }
                putString("ecoUserId", eco.userId)
                putBoolean("ecoIsOwner", eco.isOwner)
                putString("ecoDid", eco.did)
            }
            request.chipseaLibPath?.let { putString("ecoChipseaLibPath", it) }
            request.beaconKey?.let { putByteArray("beaconKey", it.copyOf()) }
        }
    }

    private const val MI_FITNESS_IDENTITY = "mifitness"
}
