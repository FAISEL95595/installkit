package com.faisel.installkit.shizuku

import android.content.Context
import android.content.pm.PackageManager
import com.faisel.installkit.Method
import com.faisel.installkit.PrivilegedBackend
import com.faisel.installkit.SessionHost
import com.faisel.installkit.privileged.PrivilegedHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.sui.Sui
import kotlin.coroutines.resume

class ShizukuBackend : PrivilegedBackend {

    override val method: Method = Method.SHIZUKU

    @Volatile
    private var suiChecked = false

    private fun ensureSui(context: Context) {
        if (suiChecked) return
        runCatching { Sui.init(context.packageName) }
        suiChecked = true
    }

    private fun alive(): Boolean = runCatching { Shizuku.pingBinder() && !Shizuku.isPreV11() }.getOrDefault(false)

    private fun granted(): Boolean = runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    override fun isReady(context: Context): Boolean {
        ensureSui(context)
        return alive() && granted()
    }

    override suspend fun prepare(context: Context): Boolean {
        ensureSui(context)
        if (!alive()) return false
        if (granted()) return true
        val code = 0x1a57
        val result = withTimeoutOrNull(120_000) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    val listener = object : Shizuku.OnRequestPermissionResultListener {
                        override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                            if (requestCode != code) return
                            Shizuku.removeRequestPermissionResultListener(this)
                            if (cont.isActive) cont.resume(grantResult == PackageManager.PERMISSION_GRANTED)
                        }
                    }
                    Shizuku.addRequestPermissionResultListener(listener)
                    cont.invokeOnCancellation { Shizuku.removeRequestPermissionResultListener(listener) }
                    Shizuku.requestPermission(code)
                }
            }
        }
        return result == true
    }

    override suspend fun openHost(context: Context): SessionHost {
        val root = Shizuku.getUid() == 0
        return PrivilegedHost(
            context,
            Method.SHIZUKU,
            true,
            { ShizukuBinderWrapper(it) },
            if (root) context.packageName else "com.android.shell",
        )
    }
}
