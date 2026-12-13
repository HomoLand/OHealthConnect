package io.github.homoland.ohealthconnect.xiaomi

import android.content.Context
import android.util.Log
import io.github.homoland.ohealthconnect.BridgeConstants

internal object MiHomeRootReader {
    private const val TAG = BridgeConstants.LOG_TAG
    private const val MAX_SNAPSHOT_BYTES = 512 * 1024
    private const val MSG_UNSUPPORTED = "无法读取米家缓存，请检查 root 权限和米家版本"
    private const val MSG_UNAVAILABLE = "root 读取米家缓存失败，请检查模块授权后重试"

    @Synchronized
    fun read(context: Context): MiHomeSession {
        val shell = RootShellSnapshot.requireRootShell(
            context = context,
            targetPackage = "com.xiaomi.smarthome",
            notInstalledCode = "NOT_INSTALLED",
            notInstalledMessage = "请先安装米家并绑定体脂秤",
        )
        return try {
            val user = context.applicationInfo.uid / 100000
            require(user >= 0)
            val prefsDir = "/data/user/$user/com.xiaomi.smarthome/shared_prefs"
            if (!shell.newJob().add("[ -d '$prefsDir' ]").exec().isSuccess) {
                throw MiHomeFailure("NOT_LOGGED_IN", "请先在米家登录并绑定体脂秤")
            }
            val emptyXml = "<map/>".toByteArray()
            val account = RootShellSnapshot.readFixedFile(
                shell, "$prefsDir/com.xiaomi.smarthome.account.xml", MAX_SNAPSHOT_BYTES, emptyXml, MSG_UNSUPPORTED, MSG_UNAVAILABLE,
            )!!
            val identity = RootShellSnapshot.readFixedFile(
                shell, "$prefsDir/AndroidIdUtils.xml", MAX_SNAPSHOT_BYTES, emptyXml, MSG_UNSUPPORTED, MSG_UNAVAILABLE,
            )!!
            val region = RootShellSnapshot.readFixedFile(
                shell, "$prefsDir/com.xiaomi.smarthome.globaldynamicsetting.xml", MAX_SNAPSHOT_BYTES, emptyXml, MSG_UNSUPPORTED, MSG_UNAVAILABLE,
            )!!
            val mmkv = RootShellSnapshot.readFixedFile(
                shell, "/data/user/$user/com.xiaomi.smarthome/files/mmkv/smart.android.id.data.info", MAX_SNAPSHOT_BYTES, null, MSG_UNSUPPORTED, MSG_UNAVAILABLE,
            )
            MiHomeSessionCodec.parse(account, identity, region, mmkv)
        } catch (error: MiHomeFailure) {
            if (error.code in setOf("NOT_LOGGED_IN", "CACHE_UNSUPPORTED", "ACCOUNT_CHANGED")) {
                MiCredentialStore(context).clearMiHome()
            }
            Log.e(TAG, "MiHomeRootReader failed: code=${error.code}")
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "MiHomeRootReader error: ${error.javaClass.simpleName}")
            throw MiHomeFailure("ROOT_UNAVAILABLE", MSG_UNAVAILABLE)
        }
    }

    internal fun decodeShellSnapshot(exitCode: Int, stdoutLines: List<String>, missingDefault: ByteArray?): ByteArray? =
        RootShellSnapshot.decodeSnapshot(
            exitCode = exitCode,
            stdoutLines = stdoutLines,
            maxBytes = MAX_SNAPSHOT_BYTES,
            missingDefault = missingDefault,
            unsupportedMessage = MSG_UNSUPPORTED,
            unavailableMessage = MSG_UNAVAILABLE,
        )
}
