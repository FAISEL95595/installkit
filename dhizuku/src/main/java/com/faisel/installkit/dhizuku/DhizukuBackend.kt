package com.faisel.installkit.dhizuku

import android.content.Context
import android.content.pm.PackageManager
import com.faisel.installkit.Method
import com.faisel.installkit.PrivilegedBackend
import com.faisel.installkit.SessionHost
import com.faisel.installkit.privileged.PrivilegedHost
import com.rosan.dhizuku.api.Dhizuku
import com.rosan.dhizuku.api.DhizukuRequestPermissionListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class DhizukuBackend : PrivilegedBackend {

    override val method: Method = Method.DHIZUKU

    private fun init(context: Context): Boolean = runCatching { Dhizuku.init(context.applicationContext) }.getOrDefault(false)

    override fun isReady(context: Context): Boolean =
        init(context) && runCatching { Dhizuku.isPermissionGranted() }.getOrDefault(false)

    override suspend fun prepare(context: Context): Boolean {
        if (!init(context)) return false
        if (runCatching { Dhizuku.isPermissionGranted() }.getOrDefault(false)) return true
        val result = withTimeoutOrNull(120_000) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    Dhizuku.requestPermission(object : DhizukuRequestPermissionListener() {
                        override fun onRequestPermission(grantResult: Int) {
                            if (cont.isActive) cont.resume(grantResult == PackageManager.PERMISSION_GRANTED)
                        }
                    })
                }
            }
        }
        return result == true
    }

    override suspend fun openHost(context: Context): SessionHost {
        if (!init(context)) throw IllegalStateException("Dhizuku is not available")
        val owner = Dhizuku.getOwnerPackageName() ?: throw IllegalStateException("Dhizuku has no owner package")
        return PrivilegedHost(context, Method.DHIZUKU, false, { Dhizuku.binderWrapper(it) }, owner)
    }
}
