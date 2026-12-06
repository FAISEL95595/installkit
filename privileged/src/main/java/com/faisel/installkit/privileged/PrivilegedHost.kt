package com.faisel.installkit.privileged

import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.IInterface
import android.os.Process
import com.faisel.installkit.Method
import com.faisel.installkit.SessionHost
import org.lsposed.hiddenapibypass.HiddenApiBypass

class PrivilegedHost(
    context: Context,
    override val method: Method,
    override val shellLevel: Boolean,
    private val wrap: (IBinder) -> IBinder,
    installerPackageName: String,
) : SessionHost {

    private val userId: Int = Process.myUid() / 100000
    private val iInstaller: Any
    private val installer: PackageInstaller

    init {
        HiddenApi.exempt()
        val pmBinder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, "package") as IBinder
        val ipm = asInterface("android.content.pm.IPackageManager", wrap(pmBinder))
        val raw = ipm.javaClass.getMethod("getPackageInstaller").invoke(ipm) as IInterface
        iInstaller = asInterface("android.content.pm.IPackageInstaller", wrap(raw.asBinder()))
        installer = newInstaller(context, iInstaller, installerPackageName)
    }

    override fun createSession(params: PackageInstaller.SessionParams): Int = installer.createSession(params)

    override fun openSession(sessionId: Int): PackageInstaller.Session {
        val raw = iInstaller.javaClass.getMethod("openSession", Int::class.javaPrimitiveType).invoke(iInstaller, sessionId) as IInterface
        val wrapped = asInterface("android.content.pm.IPackageInstallerSession", wrap(raw.asBinder()))
        val ctor = PackageInstaller.Session::class.java.getDeclaredConstructor(Class.forName("android.content.pm.IPackageInstallerSession"))
        ctor.isAccessible = true
        return ctor.newInstance(wrapped)
    }

    override fun abandonSession(sessionId: Int) = installer.abandonSession(sessionId)

    override fun uninstall(packageName: String, statusReceiver: IntentSender) = installer.uninstall(packageName, statusReceiver)

    override fun addInstallFlags(params: PackageInstaller.SessionParams, flags: Int) {
        val f = PackageInstaller.SessionParams::class.java.getDeclaredField("installFlags")
        f.isAccessible = true
        f.setInt(params, f.getInt(params) or flags)
    }

    private fun asInterface(name: String, binder: IBinder): Any =
        Class.forName("$name\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            ?: throw IllegalStateException("$name unavailable")

    private fun newInstaller(context: Context, iInstaller: Any, pkg: String): PackageInstaller {
        val iface = Class.forName("android.content.pm.IPackageInstaller")
        for (c in PackageInstaller::class.java.declaredConstructors) {
            val t = c.parameterTypes
            val args: Array<Any?>? = when {
                t.size == 5 && t[0] == Context::class.java && t[1] == PackageManager::class.java && t[2] == iface ->
                    arrayOf(context, context.packageManager, iInstaller, pkg, userId)
                t.size == 3 && t[0] == iface && t[1] == String::class.java ->
                    arrayOf(iInstaller, pkg, userId)
                t.size == 4 && t[0] == iface && t[1] == String::class.java && t[2] == String::class.java ->
                    arrayOf(iInstaller, pkg, null, userId)
                else -> null
            }
            if (args != null) {
                c.isAccessible = true
                return c.newInstance(*args) as PackageInstaller
            }
        }
        throw IllegalStateException("no usable PackageInstaller constructor on API ${Build.VERSION.SDK_INT}")
    }
}

object HiddenApi {
    @Volatile
    private var done = false

    fun exempt() {
        if (done) return
        if (Build.VERSION.SDK_INT >= 28) HiddenApiBypass.addHiddenApiExemptions("")
        done = true
    }
}
