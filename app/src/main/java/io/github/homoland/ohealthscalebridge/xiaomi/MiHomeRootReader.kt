package io.github.homoland.ohealthscalebridge.xiaomi

import android.content.Context
import android.os.Looper
import android.os.UserManager
import android.util.Log
import com.topjohnwu.superuser.Shell
import io.github.homoland.ohealthscalebridge.BridgeConstants
import java.util.Base64

internal object MiHomeRootReader {
    private const val TAG = BridgeConstants.LOG_TAG
    private const val MAX_SNAPSHOT_BYTES = 512 * 1024

    init {
        try {
            Shell.setDefaultBuilder(Shell.Builder.create().setFlags(Shell.FLAG_MOUNT_MASTER))
        } catch (_: IllegalStateException) {
            // Global shell already initialized.
        }
    }

    @Synchronized
    fun read(context: Context): MiHomeSession {
        check(Looper.myLooper() != Looper.getMainLooper())
        try {
            context.packageManager.getApplicationInfo("com.xiaomi.smarthome", 0)
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            throw MiHomeFailure("NOT_INSTALLED", "请先安装米家并绑定体脂秤")
        }
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) {
            throw MiHomeFailure("USER_LOCKED", "请先解锁手机")
        }
        val shell = Shell.getShell()
        if (!shell.isRoot) {
            shell.close()
            throw MiHomeFailure("ROOT_DENIED", "模块未获得 root 权限，请在 root 管理器中授权桥接模块后重试")
        }
        return try {
            val user = context.applicationInfo.uid / 100000
            require(user >= 0)
            val prefsDir = "/data/user/$user/com.xiaomi.smarthome/shared_prefs"
            if (!shell.newJob().add("[ -d '$prefsDir' ]").exec().isSuccess) {
                throw MiHomeFailure("NOT_LOGGED_IN", "请先在米家登录并绑定体脂秤")
            }
            val emptyXml = "<map/>".toByteArray()
            val account = readFixedFileViaShell(shell, "$prefsDir/com.xiaomi.smarthome.account.xml", emptyXml)!!
            val identity = readFixedFileViaShell(shell, "$prefsDir/AndroidIdUtils.xml", emptyXml)!!
            val region = readFixedFileViaShell(shell, "$prefsDir/com.xiaomi.smarthome.globaldynamicsetting.xml", emptyXml)!!
            val mmkv = readFixedFileViaShell(
                shell,
                "/data/user/$user/com.xiaomi.smarthome/files/mmkv/smart.android.id.data.info",
                null,
            )
            MiHomeSessionCodec.parse(account, identity, region, mmkv)
        } catch (error: MiHomeFailure) {
            if (error.code in setOf("NOT_LOGGED_IN", "CACHE_UNSUPPORTED", "ACCOUNT_CHANGED")) {
                MiCredentialStore(context).clear()
            }
            Log.e(TAG, "MiHomeRootReader failed: code=${error.code}")
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "MiHomeRootReader error: ${error.javaClass.simpleName}")
            throw MiHomeFailure("ROOT_UNAVAILABLE", "root 读取米家缓存失败，请检查模块授权后重试")
        }
    }

    private fun readFixedFileViaShell(shell: Shell, path: String, missingDefault: ByteArray?): ByteArray? {
        val cmd = "if [ ! -e '$path' ]; then printf 'MISSING\\n'; " +
            "elif [ -L '$path' ] || [ ! -f '$path' ]; then (exit 2); " +
            "elif [ \"\$(wc -c < '$path')\" -gt $MAX_SNAPSHOT_BYTES ]; then (exit 3); " +
            "else base64 '$path'; fi"
        val out = ArrayList<String>()
        val result = shell.newJob().add(cmd).to(out).exec()
        return decodeShellSnapshot(result.code, result.out, missingDefault)
    }

    internal fun decodeShellSnapshot(exitCode: Int, stdoutLines: List<String>, missingDefault: ByteArray?): ByteArray? {
        if (exitCode == 2 || exitCode == 3) {
            throw MiHomeFailure("CACHE_UNSUPPORTED", "无法读取米家缓存，请检查 root 权限和米家版本")
        }
        if (exitCode != 0) {
            throw MiHomeFailure("ROOT_UNAVAILABLE", "root 读取米家缓存失败，请检查模块授权后重试")
        }
        val text = stdoutLines.joinToString("\n").trim()
        if (text == "MISSING") return missingDefault
        val decoded = try {
            Base64.getMimeDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            throw MiHomeFailure("CACHE_UNSUPPORTED", "无法读取米家缓存，请检查 root 权限和米家版本")
        }
        if (decoded.size > MAX_SNAPSHOT_BYTES) {
            throw MiHomeFailure("CACHE_UNSUPPORTED", "无法读取米家缓存，请检查 root 权限和米家版本")
        }
        return decoded
    }
}
