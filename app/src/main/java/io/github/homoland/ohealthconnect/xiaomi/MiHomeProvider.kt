package io.github.homoland.ohealthconnect.xiaomi

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.BridgeFormat
import io.github.homoland.ohealthconnect.device.xiaomi.AuthSource
import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels
import io.github.homoland.ohealthconnect.healthconnect.HealthConnectCompanionStore
import io.github.homoland.ohealthconnect.healthconnect.HealthConnectCompanionWriter
import io.github.homoland.ohealthconnect.healthconnect.HealthConnectPayloadCodec

internal object MiHomeCallerPolicy {
    fun allowed(callingUid: Int, hostUid: Int, moduleUid: Int) = callingUid == hostUid && callingUid / 100000 == moduleUid / 100000
    inline fun resolveHostUid(lookup: () -> Int): Int =
        runCatching { lookup() }.getOrElse { throw SecurityException("Caller not allowed") }
}

class MiHomeProvider : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = checkNotNull(context)
        val hostUid = MiHomeCallerPolicy.resolveHostUid {
            ctx.packageManager.getApplicationInfo(BridgeConstants.TARGET_PACKAGE, 0).uid
        }
        if (!MiHomeCallerPolicy.allowed(Binder.getCallingUid(), hostUid, ctx.applicationInfo.uid)) throw SecurityException("Caller not allowed")
        val account = extras?.getString("account") ?: throw IllegalArgumentException("Missing account")
        require(account.isNotEmpty() && account.length <= 256)
        return try {
            when (method) {
                "begin" -> {
                    val model = extras.getString("model") ?: error("Missing model")
                    require(XiaomiModels.needsKey(model))
                    Bundle().apply { putString("id", MiHomeSync.begin(account, model).id) }
                }
                "status", "cancel", "list" -> {
                    val request = MiHomeSync.find(arg.orEmpty())?.takeIf { it.account == account }
                    if (request == null) Bundle().apply { putString("state", "CANCELLED"); putString("message", "读取已取消或模块已重启，请重试") }
                    else if (method == "cancel") { MiHomeSync.cancel(request.id); Bundle() }
                    else if (method == "list") Bundle().apply { putStringArrayList("devices", ArrayList(request.devices.map { it.name })) }
                    else MiHomeSync.status(request)
                }
                "credential" -> {
                    val mac = BridgeFormat.normalizeMac(arg) ?: throw IllegalArgumentException("Invalid mac")
                    val requestedModel = extras.getString("model")?.takeIf { it.isNotBlank() }
                    val store = MiCredentialStore(ctx)
                    var miHomeError: Exception? = null
                    val miHomeCredential = try {
                        val identity = MiHomeRootReader.read(ctx).identity
                        store.invalidateIdentity(identity)
                        store.get(account, mac, identity)
                    } catch (err: Exception) {
                        miHomeError = err
                        null
                    }
                    val credential = miHomeCredential ?: store.get(account, mac, "mifitness")
                    if (credential != null) {
                        try {
                            Bundle().apply {
                                putByteArray("key", credential.key.copyOf())
                                putString("model", credential.device.model)
                            }
                        } finally {
                            credential.key.fill(0)
                        }
                    } else if (requestedModel != null && XiaomiModels.supportsSource(requestedModel, AuthSource.MI_FITNESS)) {
                        val spec = XiaomiModels.spec(requestedModel)
                        if (spec != null && spec.cloudModels.isNotEmpty() && requestedModel != XiaomiModels.MS3001) {
                            val beacon = try {
                                MiFitnessRootReader.readBeaconKey(ctx, mac, spec.cloudModels)
                            } catch (mfErr: Exception) {
                                throw chooseCredentialError(miHomeError, mfErr)
                            }
                            try {
                                Bundle().apply {
                                    putByteArray("key", beacon.beaconKey.copyOf())
                                    putString("model", beacon.model)
                                }
                            } finally {
                                beacon.wipe()
                            }
                        } else {
                            throw (miHomeError ?: MiHomeFailure("KEY_UNAVAILABLE", "设备凭证已失效，请在添加设备页面重新读取"))
                        }
                    } else {
                        throw (miHomeError ?: MiHomeFailure("KEY_UNAVAILABLE", "设备凭证已失效，请在添加设备页面重新读取"))
                    }
                }
                "remove" -> {
                    val mac = BridgeFormat.normalizeMac(arg) ?: arg.orEmpty()
                    MiCredentialStore(ctx).remove(account, mac)
                    Bundle()
                }
                "scale_history" -> {
                    val model = extras.getString("model") ?: error("Missing model")
                    require(XiaomiModels.supportsEcoCloudHistory(model))
                    val beginTimeMs = extras.getLong("beginTimeMs", 0L).coerceAtLeast(0L)
                    val limit = extras.getInt("limit", 20).coerceIn(1, 50)
                    val mac = BridgeFormat.normalizeMac(extras.getString("mac")) ?: extras.getString("mac")
                    val session = MiHomeRootReader.read(ctx)
                    val explicitDid = extras.getString("did")?.takeIf { it.isNotBlank() }
                    val storedDid = explicitDid ?: mac?.takeIf { it.isNotBlank() }?.let {
                        val cred = MiCredentialStore(ctx).get(account, it, session.identity)
                        try { cred?.device?.did } finally { cred?.key?.fill(0) }
                    }
                    val resolvedDid = storedDid ?: if (model == XiaomiModels.MS3001 && !mac.isNullOrBlank()) {
                        val cloudModel = XiaomiModels.ecoCloudModel(model)
                        cloudModel?.let { cm ->
                            runCatching {
                                val eco = MiFitnessRootReader.readCredential(ctx, mac, cm)
                                try { eco.did } finally { eco.wipe() }
                            }.getOrNull()
                        }
                    } else {
                        null
                    }
                    val records = MiCloudClient(session).ecoScaleHistory(model, beginTimeMs, limit, resolvedDid)
                    Bundle().apply { putString("records", EcoScaleCodec.encodeRecords(records)) }
                }
                "eco_credential" -> {
                    val mac = BridgeFormat.normalizeMac(arg) ?: throw IllegalArgumentException("Invalid mac")
                    val model = extras.getString("model") ?: error("Missing model")
                    require(model == XiaomiModels.MS3001)
                    val cloudModel = XiaomiModels.ecoCloudModel(model) ?: error("Unsupported eco model")
                    val cred = MiFitnessRootReader.readCredential(ctx, mac, cloudModel)
                    try {
                        Bundle().apply {
                            putByteArray("token", cred.token.copyOf())
                            cred.fallbackToken?.let { putByteArray("fallbackToken", it.copyOf()) }
                            putString("userId", cred.userId)
                            putBoolean("isOwner", cred.isOwner)
                            putString("did", cred.did)
                            MiFitnessRootReader.chipseaLibraryPath(ctx)?.let { putString("chipseaLibPath", it) }
                        }
                    } finally {
                        cred.wipe()
                    }
                }
                "hc_sync_records" -> {
                    val payload = extras.getString("payload").orEmpty()
                    require(payload.length <= HealthConnectPayloadCodec.MAX_PAYLOAD_BYTES)
                    val summary = HealthConnectCompanionWriter.ingest(ctx, payload)
                    val previouslyBlocked = extras.getBoolean("previouslyBlocked", false)
                    val fromForegroundRequest = extras.getBoolean("fromForegroundRequest", false)
                    when (resolveBgIpcStateAction(fromForegroundRequest, previouslyBlocked, summary.allSucceeded)) {
                        BgIpcStateAction.CLEAR_BLOCKED -> HealthConnectCompanionStore.clearBackgroundIpcBlocked(ctx)
                        BgIpcStateAction.RECORD_BLOCKED -> HealthConnectCompanionStore.recordBackgroundIpcBlocked(ctx, System.currentTimeMillis())
                        BgIpcStateAction.NONE -> Unit
                    }
                    Bundle().apply {
                        putInt("inserted", summary.insertedCount)
                        putInt("queued", summary.queuedCount)
                        putInt("scaleInserted", summary.scaleInsertedCount)
                        putInt("skinTempInserted", summary.skinTempInsertedCount)
                        putInt("activeCalInserted", summary.activeCalInsertedCount)
                        putBoolean("allSucceeded", summary.allSucceeded)
                        putInt("scaleQueued", summary.scaleQueuedCount)
                        putInt("skinTempQueued", summary.skinTempQueuedCount)
                        putInt("activeCalQueued", summary.activeCalQueuedCount)
                        putBoolean("scaleSucceeded", summary.scaleSucceeded)
                        putBoolean("skinTempSucceeded", summary.skinTempSucceeded)
                        putBoolean("activeCalSucceeded", summary.activeCalSucceeded)
                    }
                }
                "module_settings" -> Bundle().apply {
                    putBoolean("bleHrsBroadcastEnabled", HealthConnectCompanionStore.isBleHrsBroadcastEnabled(ctx))
                }
                else -> throw IllegalArgumentException("Unknown operation")
            }
        } catch (error: MiHomeFailure) {
            android.util.Log.e(BridgeConstants.LOG_TAG, "MiHomeProvider failure: method=$method code=${error.code}")
            Bundle().apply { putString("error", error.code); putString("message", error.message) }
        } catch (error: Exception) {
            android.util.Log.e(BridgeConstants.LOG_TAG, "MiHomeProvider error: method=$method type=${error.javaClass.simpleName}")
            Bundle().apply { putString("error", "UNAVAILABLE"); putString("message", "模块服务不可用，请打开模块检查授权后重试") }
        }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?) = throw UnsupportedOperationException()
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException()

    internal enum class BgIpcStateAction { NONE, RECORD_BLOCKED, CLEAR_BLOCKED }

    internal companion object {
        internal fun resolveBgIpcStateAction(
            fromForegroundRequest: Boolean,
            previouslyBlocked: Boolean,
            allSucceeded: Boolean,
        ): BgIpcStateAction = when {
            !fromForegroundRequest && allSucceeded -> BgIpcStateAction.CLEAR_BLOCKED
            fromForegroundRequest && previouslyBlocked -> BgIpcStateAction.RECORD_BLOCKED
            else -> BgIpcStateAction.NONE
        }

        internal fun chooseCredentialError(miHomeError: Exception?, miFitnessError: Exception): Exception {
            if (miHomeError == null) return miFitnessError
            val mfCode = (miFitnessError as? MiHomeFailure)?.code
            val mhCode = (miHomeError as? MiHomeFailure)?.code
            return when {
                mfCode == "MI_FITNESS_NOT_INSTALLED" -> miHomeError
                mfCode == "ECO_CREDENTIAL_UNAVAILABLE" && mhCode != "NOT_INSTALLED" -> miHomeError
                else -> miFitnessError
            }
        }
    }
}
