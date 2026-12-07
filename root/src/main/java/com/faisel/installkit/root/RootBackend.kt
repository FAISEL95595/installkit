package com.faisel.installkit.root

import android.content.Context
import com.faisel.installkit.CommandHost
import com.faisel.installkit.CommandResult
import com.faisel.installkit.InstallFlags
import com.faisel.installkit.InstallHost
import com.faisel.installkit.Method
import com.faisel.installkit.PrivilegedBackend
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class RootBackend : PrivilegedBackend {

    override val method: Method = Method.ROOT

    override fun isReady(context: Context): Boolean = Shell.isAppGrantedRoot() == true

    override suspend fun prepare(context: Context): Boolean = withContext(Dispatchers.IO) {
        runCatching { Shell.getShell().isRoot }.getOrDefault(false)
    }

    override suspend fun openHost(context: Context): InstallHost {
        val shell = withContext(Dispatchers.IO) { Shell.getShell() }
        if (!shell.isRoot) throw IllegalStateException("root was not granted")
        return RootHost(context.packageName)
    }

    private class RootHost(private val installer: String) : CommandHost {
        override val method: Method = Method.ROOT

        override fun install(
            packageName: String,
            apks: List<Pair<String, File>>,
            inherit: Boolean,
            flags: Int,
            onProgress: (Float) -> Unit,
        ): CommandResult {
            val opts = StringBuilder("-i ").append(q(installer))
            if (flags and InstallFlags.REPLACE_EXISTING != 0) opts.append(" -r")
            if (flags and InstallFlags.REQUEST_DOWNGRADE != 0) opts.append(" -d")
            if (flags and InstallFlags.ALLOW_TEST != 0) opts.append(" -t")
            if (flags and InstallFlags.BYPASS_LOW_TARGET_SDK_BLOCK != 0) opts.append(" --bypass-low-target-sdk-block")
            if (inherit) opts.append(" -p ").append(q(packageName))
            val total = apks.sumOf { it.second.length() }
            val create = run("pm install-create $opts -S $total")
            val session = Regex("\\[(\\d+)]").find(create.output)?.groupValues?.get(1)
                ?: return CommandResult(false, create.output.ifEmpty { "pm install-create failed" })
            apks.forEachIndexed { i, (name, file) ->
                val w = run("pm install-write -S ${file.length()} $session ${q(name)} ${q(file.absolutePath)}")
                if (!w.success) {
                    run("pm install-abandon $session")
                    return CommandResult(false, w.output.ifEmpty { "pm install-write failed for $name" })
                }
                onProgress((i + 1f) / (apks.size + 1))
            }
            val commit = run("pm install-commit $session")
            onProgress(1f)
            return commit
        }

        override fun uninstall(packageName: String): CommandResult = run("pm uninstall ${q(packageName)}")

        override fun copyObb(source: File, packageName: String, fileName: String): CommandResult {
            val user = android.os.Process.myUid() / 100000
            val dir = if (android.os.Build.VERSION.SDK_INT >= 30) "/data/media/$user/Android/obb/$packageName" else "/data/media/obb/$packageName"
            val target = "$dir/$fileName"
            val r = Shell.cmd(
                "mkdir -p ${q(dir)} && cat ${q(source.absolutePath)} > ${q("$target.part")} && mv -f ${q("$target.part")} ${q(target)} " +
                    "&& chown -R 1023:1079 ${q(dir)} && chmod 2771 ${q(dir)} && chmod 660 ${q(target)} && echo Success"
            ).exec()
            val out = (r.out + r.err).joinToString("\n").trim()
            return CommandResult(r.isSuccess && out.contains("Success"), out)
        }

        private fun run(cmd: String): CommandResult {
            val r = Shell.cmd(cmd).exec()
            val out = (r.out + r.err).joinToString("\n").trim()
            return CommandResult(r.isSuccess && out.contains("Success"), out)
        }

        private fun q(s: String): String = "'" + s.replace("'", "'\\''") + "'"
    }
}
