package io.github.homoland.ohealthconnect.xiaomi

import android.content.Context
import android.os.Looper
import android.os.UserManager
import com.topjohnwu.superuser.Shell
import java.util.Base64

/** Shared libsu root-shell guard and symlink-safe fixed-size snapshot reader. */
internal object RootShellSnapshot {
    private val builderConfigured = runCatching {
        Shell.setDefaultBuilder(Shell.Builder.create().setFlags(Shell.FLAG_MOUNT_MASTER))
    }

    fun requireRootShell(
        context: Context,
        targetPackage: String,
        notInstalledCode: String,
        notInstalledMessage: String,
    ): Shell {
        builderConfigured
        check(Looper.myLooper() != Looper.getMainLooper())
        try {
            context.packageManager.getApplicationInfo(targetPackage, 0)
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            throw MiHomeFailure(notInstalledCode, notInstalledMessage)
        }
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) {
            throw MiHomeFailure("USER_LOCKED", "请先解锁手机")
        }
        val shell = Shell.getShell()
        if (!shell.isRoot) {
            shell.close()
            throw MiHomeFailure("ROOT_DENIED", "模块未获得 root 权限，请在 root 管理器中授权桥接模块后重试")
        }
        return shell
    }

    internal fun isSafePath(path: String): Boolean {
        if (!path.startsWith('/')) return false
        if (path.any { it == '\'' || it == '\n' || it == '\r' || it == '\u0000' }) return false
        return path.split('/').none { it == ".." }
    }

    internal fun buildReadCommand(path: String, maxBytes: Int): String {
        require(isSafePath(path)) { "Unsafe root snapshot path" }
        require(maxBytes > 0) { "maxBytes must be positive" }
        return "( if [ ! -e '$path' ]; then printf 'MISSING\\n'; " +
            "elif [ -L '$path' ] || [ ! -f '$path' ]; then exit 2; " +
            "else size=\$(wc -c < '$path' 2>/dev/null) || exit 4; " +
            "set -- \$size; size=\$1; " +
            "case \"\$size\" in ''|*[!0-9]*) exit 4 ;; esac; " +
            "if [ \"\$size\" -gt $maxBytes ]; then exit 3; else base64 '$path'; fi; fi )"
    }

    fun readFixedFile(
        shell: Shell,
        path: String,
        maxBytes: Int,
        missingDefault: ByteArray?,
        unsupportedMessage: String,
        unavailableMessage: String,
    ): ByteArray? {
        val cmd = buildReadCommand(path, maxBytes)
        val out = ArrayList<String>()
        val result = shell.newJob().add(cmd).to(out).exec()
        return decodeSnapshot(
            exitCode = result.code,
            stdoutLines = result.out,
            maxBytes = maxBytes,
            missingDefault = missingDefault,
            unsupportedMessage = unsupportedMessage,
            unavailableMessage = unavailableMessage,
        )
    }

    fun decodeSnapshot(
        exitCode: Int,
        stdoutLines: List<String>,
        maxBytes: Int,
        missingDefault: ByteArray?,
        unsupportedMessage: String,
        unavailableMessage: String,
    ): ByteArray? {
        if (exitCode == 2 || exitCode == 3) {
            throw MiHomeFailure("CACHE_UNSUPPORTED", unsupportedMessage)
        }
        if (exitCode != 0) {
            throw MiHomeFailure("ROOT_UNAVAILABLE", unavailableMessage)
        }
        val text = stdoutLines.joinToString("\n").trim()
        if (text == "MISSING") return missingDefault
        val decoded = try {
            Base64.getMimeDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            throw MiHomeFailure("CACHE_UNSUPPORTED", unsupportedMessage)
        }
        if (decoded.size > maxBytes) {
            throw MiHomeFailure("CACHE_UNSUPPORTED", unsupportedMessage)
        }
        return decoded
    }
}
