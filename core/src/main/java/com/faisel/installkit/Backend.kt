package com.faisel.installkit

import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageInstaller
import java.io.File

interface InstallHost {
    val method: Method
}

interface SessionHost : InstallHost {
    val shellLevel: Boolean
    fun createSession(params: PackageInstaller.SessionParams): Int
    fun openSession(sessionId: Int): PackageInstaller.Session
    fun abandonSession(sessionId: Int)
    fun uninstall(packageName: String, statusReceiver: IntentSender)
    fun addInstallFlags(params: PackageInstaller.SessionParams, flags: Int)
}

interface CommandHost : InstallHost {
    fun install(packageName: String, apks: List<Pair<String, File>>, inherit: Boolean, flags: Int, onProgress: (Float) -> Unit): CommandResult
    fun uninstall(packageName: String): CommandResult
    fun copyObb(source: File, packageName: String, fileName: String): CommandResult = CommandResult(false, "not supported")
}

data class CommandResult(val success: Boolean, val output: String)

interface PrivilegedBackend {
    val method: Method
    fun isReady(context: Context): Boolean
    suspend fun prepare(context: Context): Boolean
    suspend fun openHost(context: Context): InstallHost
}

object InstallFlags {
    const val REPLACE_EXISTING = 0x00000002
    const val ALLOW_TEST = 0x00000004
    const val REQUEST_DOWNGRADE = 0x00000080
    const val BYPASS_LOW_TARGET_SDK_BLOCK = 0x01000000
}
