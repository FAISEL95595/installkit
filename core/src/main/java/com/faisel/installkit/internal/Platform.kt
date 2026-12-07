package com.faisel.installkit.internal

import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.faisel.installkit.InstallError
import com.faisel.installkit.InstallKitException
import com.faisel.installkit.InstallSource
import com.faisel.installkit.Method
import com.faisel.installkit.SessionHost
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile

internal class NativeHost(context: Context, override val method: Method) : SessionHost {
    private val installer = context.packageManager.packageInstaller
    override val shellLevel: Boolean = false
    override fun createSession(params: PackageInstaller.SessionParams): Int = installer.createSession(params)
    override fun openSession(sessionId: Int): PackageInstaller.Session = installer.openSession(sessionId)
    override fun abandonSession(sessionId: Int) = installer.abandonSession(sessionId)
    override fun uninstall(packageName: String, statusReceiver: IntentSender) = installer.uninstall(packageName, statusReceiver)
    override fun addInstallFlags(params: PackageInstaller.SessionParams, flags: Int) {}
}

internal object Device {
    fun spec(context: Context): DeviceSpec {
        val langs = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 24) {
            val list = context.resources.configuration.locales
            for (i in 0 until list.size()) langs.add(list[i].language)
        } else {
            @Suppress("DEPRECATION")
            langs.add(context.resources.configuration.locale.language)
        }
        if (langs.isEmpty()) langs.add(Locale.getDefault().language)
        return DeviceSpec(
            sdk = Build.VERSION.SDK_INT,
            abis = Build.SUPPORTED_ABIS.toList(),
            densityDpi = context.resources.displayMetrics.densityDpi,
            languages = langs,
        )
    }

    fun isDeviceOwner(context: Context): Boolean = runCatching {
        (context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager).isDeviceOwnerApp(context.packageName)
    }.getOrDefault(false)

    fun isProfileOwner(context: Context): Boolean = runCatching {
        (context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager).isProfileOwnerApp(context.packageName)
    }.getOrDefault(false)

    fun hasInstallPermission(context: Context): Boolean =
        context.checkSelfPermission("android.permission.INSTALL_PACKAGES") == PackageManager.PERMISSION_GRANTED

    fun canRequestInstalls(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 26) context.packageManager.canRequestPackageInstalls() else true

    fun canUpdateWithoutUserAction(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 31 &&
            context.checkSelfPermission("android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION") == PackageManager.PERMISSION_GRANTED

    @SuppressLint("PackageManagerGetSignatures")
    @Suppress("DEPRECATION")
    fun installed(context: Context, packageName: String): PackageInfo? = runCatching {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        context.packageManager.getPackageInfo(packageName, flags)
    }.getOrNull()

    @Suppress("DEPRECATION")
    fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    @Suppress("DEPRECATION")
    fun signers(info: PackageInfo?): List<String> {
        if (info == null) return emptyList()
        val modern = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.let { si ->
                if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory?.takeLast(1)?.toTypedArray()
            }
        } else {
            null
        }
        val sigs = modern?.takeIf { it.isNotEmpty() } ?: info.signatures
        return sigs.orEmpty().map { sha256(it.toByteArray()) }.distinct()
    }

    @SuppressLint("PackageManagerGetSignatures")
    @Suppress("DEPRECATION")
    fun archiveInfo(context: Context, file: File): PackageInfo? {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES else PackageManager.GET_SIGNATURES
        val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, flags) ?: return null
        info.applicationInfo?.let {
            it.sourceDir = file.absolutePath
            it.publicSourceDir = file.absolutePath
        }
        return info
    }

    fun label(context: Context, info: PackageInfo?): String? = runCatching {
        info?.applicationInfo?.loadLabel(context.packageManager)?.toString()
    }.getOrNull()

    fun isSystemApp(context: Context, packageName: String): Boolean = runCatching {
        val ai = context.packageManager.getApplicationInfo(packageName, 0)
        ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
    }.getOrDefault(false)

    fun obbRoot(): File = Environment.getExternalStorageDirectory()
}

internal fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun sha256(input: InputStream): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(64 * 1024)
    input.use {
        while (true) {
            val n = it.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

internal class OpenedSource(
    val container: Container,
    val wholeSource: (() -> InputStream)?,
)

internal object Sources {

    fun open(context: Context, source: InstallSource, tempDir: File): OpenedSource = when (source) {
        is InstallSource.FromFile -> OpenedSource(Container.ofFile(source.file)) { FileInputStream(source.file) }
        is InstallSource.FromUri -> openUri(context, source.uri, tempDir)
        is InstallSource.FromSplitFiles -> OpenedSource(Container.ofSplits(source.files.map { FileEntry(it) }), null)
        is InstallSource.FromSplitUris -> OpenedSource(Container.ofSplits(source.uris.map { uriEntry(context, it) }), null)
    }

    private fun openUri(context: Context, uri: Uri, tempDir: File): OpenedSource {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: throw InstallKitException(InstallError.IO, "bad file uri"))
            return OpenedSource(Container.ofFile(f)) { FileInputStream(f) }
        }
        val name = displayName(context, uri)
        val opener = { context.contentResolver.openInputStream(uri) ?: throw InstallKitException(InstallError.IO, "cannot open $uri") }
        val pfd: ParcelFileDescriptor? = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
        if (pfd != null) {
            val zip = runCatching { ZipFile(File("/proc/self/fd/${pfd.fd}")) }.getOrNull()
            if (zip != null) {
                val size = pfd.statSize
                val whole = StreamEntry(name ?: "package.apk", size, opener)
                return OpenedSource(Container.ofZipFile(zip, name, whole, listOf(Closeable { pfd.close() })), opener)
            }
            pfd.close()
        }
        tempDir.mkdirs()
        val tmp = File.createTempFile("src", ".tmp", tempDir)
        try {
            opener().use { input -> tmp.outputStream().use { input.copyTo(it, 64 * 1024) } }
            val zip = ZipFile(tmp)
            val whole = FileEntry(tmp, name ?: tmp.name)
            return OpenedSource(Container.ofZipFile(zip, name, whole, listOf(Closeable { tmp.delete() })), opener)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun uriEntry(context: Context, uri: Uri): Entry {
        if (uri.scheme == "file") return FileEntry(File(uri.path ?: ""))
        val name = displayName(context, uri) ?: (uri.lastPathSegment ?: "split.apk")
        val size = runCatching { context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } }.getOrNull() ?: -1L
        return StreamEntry(name, size) {
            context.contentResolver.openInputStream(uri) ?: throw InstallKitException(InstallError.IO, "cannot open $uri")
        }
    }

    private fun displayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()
}
