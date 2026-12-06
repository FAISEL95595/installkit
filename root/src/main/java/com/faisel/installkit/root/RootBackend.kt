package com.faisel.installkit.root

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.ServiceConnection
import android.content.pm.PackageInstaller
import android.os.IBinder
import android.os.Process
import com.faisel.installkit.Method
import com.faisel.installkit.PrivilegedBackend
import com.faisel.installkit.SessionHost
import com.faisel.installkit.privileged.ForwardedBinder
import com.faisel.installkit.privileged.ForwardingBinder
import com.faisel.installkit.privileged.PrivilegedHost
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class RootBackend : PrivilegedBackend {

    override val method: Method = Method.ROOT

    override fun isReady(context: Context): Boolean = Shell.isAppGrantedRoot() == true

    override suspend fun prepare(context: Context): Boolean = withContext(Dispatchers.IO) {
        runCatching { Shell.getShell().isRoot }.getOrDefault(false)
    }

    override suspend fun openHost(context: Context): SessionHost {
        val remote = Connection.get(context)
        val host = PrivilegedHost(context, Method.ROOT, true, { ForwardedBinder(it, remote) }, context.packageName)
        return RootHost(context, host)
    }

    private class RootHost(private val context: Context, private val inner: PrivilegedHost) : SessionHost by inner {
        override fun uninstall(packageName: String, statusReceiver: IntentSender) {
            try {
                inner.uninstall(packageName, statusReceiver)
            } catch (e: Exception) {
                val r = Shell.cmd("pm uninstall '" + packageName.replace("'", "") + "'").exec()
                val out = (r.out + r.err).joinToString("\n").trim()
                val ok = r.isSuccess && out.contains("Success")
                val fill = Intent()
                    .putExtra(PackageInstaller.EXTRA_STATUS, if (ok) PackageInstaller.STATUS_SUCCESS else PackageInstaller.STATUS_FAILURE)
                    .putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, out.ifEmpty { e.message })
                    .putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, packageName)
                statusReceiver.sendIntent(context, 0, fill, null, null)
            }
        }
    }

    private object Connection {
        @Volatile
        private var binder: IBinder? = null

        suspend fun get(context: Context): IBinder {
            binder?.takeIf { it.isBinderAlive }?.let { return it }
            val app = context.applicationContext
            val b = withTimeoutOrNull(30_000) {
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine<IBinder> { cont ->
                        val intent = Intent(app, InstallKitRootService::class.java).putExtra(EXTRA_UID, Process.myUid())
                        val conn = object : ServiceConnection {
                            override fun onServiceConnected(name: ComponentName?, service: IBinder) {
                                if (cont.isActive) cont.resume(service)
                            }

                            override fun onServiceDisconnected(name: ComponentName?) {
                                binder = null
                            }
                        }
                        RootService.bind(intent, conn)
                    }
                }
            } ?: throw IllegalStateException("the root service did not start")
            binder = b
            return b
        }
    }

    companion object {
        internal const val EXTRA_UID = "com.faisel.installkit.root.UID"
    }
}

class InstallKitRootService : RootService() {
    override fun onBind(intent: Intent): IBinder =
        ForwardingBinder(intent.getIntExtra(RootBackend.EXTRA_UID, -1))
}
