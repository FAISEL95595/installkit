package com.faisel.installkit

import android.content.Context
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import com.faisel.installkit.internal.Analyzer
import com.faisel.installkit.internal.ApkCandidate
import com.faisel.installkit.internal.FileEntry
import com.faisel.installkit.internal.ManifestReader
import com.faisel.installkit.internal.Classified
import com.faisel.installkit.internal.Device
import com.faisel.installkit.internal.Entry
import com.faisel.installkit.internal.NativeHost
import com.faisel.installkit.internal.Registry
import com.faisel.installkit.internal.Sources
import com.faisel.installkit.internal.SplitSelector
import com.faisel.installkit.internal.StatusMapper
import com.faisel.installkit.internal.Waiter
import com.faisel.installkit.internal.sha256
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipException

class InstallKit(context: Context, vararg backends: PrivilegedBackend) {

    private val app: Context = context.applicationContext
    private val backends: List<PrivilegedBackend> = backends.toList()

    fun capabilities(): Capabilities {
        val ready = backends.associate { it.method to runCatching { it.isReady(app) }.getOrDefault(false) }
        return Capabilities(
            sdkInt = Build.VERSION.SDK_INT,
            canRequestPackageInstalls = Device.canRequestInstalls(app),
            isDeviceOwner = Device.isDeviceOwner(app),
            isProfileOwner = Device.isProfileOwner(app),
            hasInstallPermission = Device.hasInstallPermission(app),
            canUpdateWithoutUserAction = Device.canUpdateWithoutUserAction(app),
            backends = ready,
            autoMethod = autoMethod(),
        )
    }

    suspend fun prepare(method: Method): Boolean {
        val b = backends.firstOrNull { it.method == method } ?: return when (method) {
            Method.NORMAL, Method.AUTO -> true
            Method.DEVICE_OWNER -> Device.isDeviceOwner(app) || Device.isProfileOwner(app)
            Method.SYSTEM -> Device.hasInstallPermission(app)
            else -> false
        }
        return runCatching { b.isReady(app) || b.prepare(app) }.getOrDefault(false)
    }

    suspend fun inspect(source: InstallSource, splits: SplitSelection = SplitSelection.Auto()): PackageDetails =
        withContext(Dispatchers.IO) {
            val temp = tempDir()
            try {
                doInspect(source, splits, temp)
            } finally {
                temp.deleteRecursively()
            }
        }

    suspend fun install(source: InstallSource, configure: InstallOptions.() -> Unit = {}): InstallResult {
        val opts = InstallOptions().apply(configure)
        return withContext(Dispatchers.IO) { runInstall(source, opts, null) }
    }

    suspend fun addSplits(packageName: String, source: InstallSource, configure: InstallOptions.() -> Unit = {}): InstallResult {
        val opts = InstallOptions().apply(configure)
        return withContext(Dispatchers.IO) { runInstall(source, opts, packageName) }
    }

    suspend fun uninstall(packageName: String, configure: UninstallOptions.() -> Unit = {}): InstallResult {
        val opts = UninstallOptions().apply(configure)
        return withContext(Dispatchers.IO) { runUninstall(packageName, opts) }
    }

    private fun autoMethod(): Method {
        if (Device.hasInstallPermission(app)) return Method.SYSTEM
        if (Device.isDeviceOwner(app) || Device.isProfileOwner(app)) return Method.DEVICE_OWNER
        for (m in listOf(Method.ROOT, Method.SHIZUKU, Method.DHIZUKU)) {
            val b = backends.firstOrNull { it.method == m } ?: continue
            if (runCatching { b.isReady(app) }.getOrDefault(false)) return m
        }
        return Method.NORMAL
    }

    private suspend fun resolveHost(requested: Method): InstallHost {
        val m = if (requested == Method.AUTO) autoMethod() else requested
        return when (m) {
            Method.NORMAL -> NativeHost(app, Method.NORMAL)
            Method.DEVICE_OWNER ->
                if (Device.isDeviceOwner(app) || Device.isProfileOwner(app)) NativeHost(app, Method.DEVICE_OWNER)
                else throw InstallKitException(InstallError.METHOD_UNAVAILABLE, "this app is not a device or profile owner")
            Method.SYSTEM ->
                if (Device.hasInstallPermission(app)) NativeHost(app, Method.SYSTEM)
                else throw InstallKitException(InstallError.METHOD_UNAVAILABLE, "INSTALL_PACKAGES is not granted")
            Method.ROOT, Method.SHIZUKU, Method.DHIZUKU -> {
                val b = backends.firstOrNull { it.method == m }
                    ?: throw InstallKitException(InstallError.METHOD_UNAVAILABLE, "no backend registered for $m")
                val ready = runCatching { b.isReady(app) || b.prepare(app) }.getOrDefault(false)
                if (!ready) throw InstallKitException(InstallError.METHOD_UNAVAILABLE, "$m is not available or not granted")
                try {
                    b.openHost(app)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: InstallKitException) {
                    throw e
                } catch (e: Throwable) {
                    throw InstallKitException(InstallError.METHOD_UNAVAILABLE, "$m: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            Method.AUTO -> throw InstallKitException(InstallError.METHOD_UNAVAILABLE, "no method")
        }
    }

    private fun tempDir(): File = File(File(app.cacheDir, "installkit"), UUID.randomUUID().toString())

    private fun progress(opts: InstallOptions, stage: Stage, fraction: Float) {
        runCatching { opts.onProgress?.invoke(InstallProgress(stage, fraction.coerceIn(0f, 1f))) }
    }

    private fun doInspect(source: InstallSource, splits: SplitSelection, temp: File): PackageDetails {
        val opened = try {
            Sources.open(app, source, temp)
        } catch (e: InstallKitException) {
            throw e
        } catch (e: ZipException) {
            throw InstallKitException(InstallError.UNSUPPORTED_FORMAT, e.message)
        } catch (e: IOException) {
            throw InstallKitException(InstallError.IO, e.message)
        }
        opened.container.use { container ->
            val analysis = Analyzer.analyze(container)
            val hasBase = analysis.apks.any { it.manifest.split.isNullOrEmpty() }
            val selection = SplitSelector.select(analysis.apks, Device.spec(app), splits, !hasBase)
            val base = selection.base ?: selection.all.first()
            val baseFile = base.candidate.entry.file ?: stage(base.candidate.entry, temp)
            val info = Device.archiveInfo(app, baseFile)
            val installed = Device.installed(app, analysis.packageName)
            val signers = Device.signers(info)
            val installedSigners = Device.signers(installed)
            val problems = selection.problems.toMutableList()
            val m = base.candidate.manifest
            val installedVersion = installed?.let { Device.versionCode(it) }
            if (installedVersion != null && hasBase && installedVersion > m.versionCode) problems.add(InstallError.VERSION_DOWNGRADE)
            if (installedSigners.isNotEmpty() && signers.isNotEmpty() && signers.toSet() != installedSigners.toSet()) {
                problems.add(InstallError.SIGNATURE_MISMATCH)
            }
            val splitInfos = selection.all.map { cl ->
                SplitInfo(
                    name = cl.name,
                    fileName = cl.candidate.entry.path,
                    kind = cl.kind,
                    qualifier = cl.qualifier,
                    forSplit = cl.owner,
                    size = cl.candidate.entry.size,
                    selected = cl in selection.chosen,
                )
            }
            return PackageDetails(
                format = analysis.format,
                packageName = analysis.packageName,
                versionCode = m.versionCode,
                versionName = m.versionName ?: info?.versionName,
                label = Device.label(app, info),
                minSdk = m.minSdk,
                targetSdk = m.targetSdk,
                splits = splitInfos,
                obbFiles = analysis.obbs.map { it.target },
                signers = signers,
                installedVersionCode = installedVersion,
                installedSigners = installedSigners,
                totalSize = splitInfos.sumOf { it.size.coerceAtLeast(0) } + analysis.obbs.sumOf { it.entry.size.coerceAtLeast(0) },
                selectedSize = splitInfos.filter { it.selected }.sumOf { it.size.coerceAtLeast(0) },
                problems = problems.distinct(),
            )
        }
    }

    private fun stage(entry: Entry, temp: File): File {
        temp.mkdirs()
        val f = File.createTempFile("stage", ".apk", temp)
        entry.open().use { input -> f.outputStream().use { input.copyTo(it, 64 * 1024) } }
        return f
    }

    private suspend fun runInstall(source: InstallSource, opts: InstallOptions, inheritPackage: String?): InstallResult {
        val temp = tempDir()
        try {
            return install(source, opts, inheritPackage, temp)
        } catch (e: CancellationException) {
            throw e
        } catch (e: InstallKitException) {
            return InstallResult.Failure(e.error, e.message)
        } catch (e: ZipException) {
            return InstallResult.Failure(InstallError.UNSUPPORTED_FORMAT, e.message)
        } catch (e: IOException) {
            return InstallResult.Failure(InstallError.IO, e.message)
        } catch (e: SecurityException) {
            return InstallResult.Failure(InstallError.BLOCKED, e.message)
        } catch (e: Exception) {
            return InstallResult.Failure(InstallError.UNKNOWN, e.message ?: e.javaClass.simpleName)
        } finally {
            temp.deleteRecursively()
        }
    }

    private suspend fun install(source: InstallSource, opts: InstallOptions, inheritPackage: String?, temp: File): InstallResult {
        progress(opts, Stage.PREPARING, 0f)
        val opened = Sources.open(app, source, temp)
        opened.container.use { container ->
            val analysis = Analyzer.analyze(container)
            val pkg = analysis.packageName
            if (inheritPackage != null && inheritPackage != pkg) {
                return InstallResult.Failure(InstallError.CONFLICT, "the splits belong to $pkg, not $inheritPackage")
            }
            val mode = if (inheritPackage != null && opts.splits is SplitSelection.Auto) SplitSelection.All else opts.splits
            val selection = SplitSelector.select(analysis.apks, Device.spec(app), mode, inheritPackage != null)
            if (InstallError.NO_MATCHING_ABI in selection.problems) {
                return InstallResult.Failure(InstallError.NO_MATCHING_ABI, "no native code split matches ${Device.spec(app).abis}")
            }
            if (InstallError.SDK_TOO_LOW in selection.problems) {
                val need = selection.chosen.maxOf { it.candidate.manifest.minSdk }
                return InstallResult.Failure(InstallError.SDK_TOO_LOW, "needs API $need, device is ${Build.VERSION.SDK_INT}")
            }
            var chosen = selection.chosen
            if (chosen.isEmpty()) return InstallResult.Failure(InstallError.INVALID, "nothing to install")
            var inherit = inheritPackage != null
            if (inherit && Build.VERSION.SDK_INT in 31..32) {
                mergeWithInstalled(pkg, chosen)?.let {
                    chosen = it
                    inherit = false
                }
            }

            progress(opts, Stage.VERIFYING, 0f)
            val staged = HashMap<Entry, File>()
            val expectedHash = opts.expectedSha256?.trim()?.lowercase()
            if (!expectedHash.isNullOrEmpty()) {
                val whole = opened.wholeSource
                    ?: return InstallResult.Failure(InstallError.HASH_MISMATCH, "a SHA-256 check needs a single-file source")
                val actual = sha256(whole())
                if (actual != expectedHash) {
                    return InstallResult.Failure(InstallError.HASH_MISMATCH, "expected $expectedHash, got $actual")
                }
            }
            if (opts.expectedSigners.isNotEmpty()) {
                val ref = selection.base ?: chosen.first()
                val file = ref.candidate.entry.file ?: stage(ref.candidate.entry, temp).also { staged[ref.candidate.entry] = it }
                val signers = Device.signers(Device.archiveInfo(app, file))
                val expected = opts.expectedSigners.map { it.replace(":", "").trim().lowercase() }.toSet()
                if (signers.isEmpty() || !signers.all { it in expected }) {
                    return InstallResult.Failure(InstallError.SIGNER_NOT_EXPECTED, "signed by ${signers.joinToString()}")
                }
            }

            val host = resolveHost(opts.method)
            val result = when (host) {
                is SessionHost -> installWithSession(host, opts, pkg, chosen, staged, inherit)
                is CommandHost -> installWithCommands(host, opts, pkg, chosen, staged, temp, inherit)
                else -> InstallResult.Failure(InstallError.METHOD_UNAVAILABLE, "unknown host ${host.javaClass.name}")
            }
            if (result !is InstallResult.Success) return result
            if (!opts.copyObb || analysis.obbs.isEmpty()) return result
            progress(opts, Stage.COPYING_OBB, 0f)
            var copied = 0
            for (obb in analysis.obbs) {
                try {
                    val target = File(Device.obbRoot(), obb.target)
                    target.parentFile?.mkdirs()
                    val part = File(target.parentFile, target.name + ".part")
                    obb.entry.open().use { input -> part.outputStream().use { input.copyTo(it, 256 * 1024) } }
                    if (obb.entry.size >= 0 && part.length() != obb.entry.size) throw IOException("short OBB write")
                    if (target.exists()) target.delete()
                    if (!part.renameTo(target)) throw IOException("cannot move ${part.name}")
                    copied++
                    progress(opts, Stage.COPYING_OBB, copied.toFloat() / analysis.obbs.size)
                } catch (e: Exception) {
                    val viaHost = (host as? CommandHost)?.let { ch ->
                        val f = stage(obb.entry, temp)
                        ch.copyObb(f, pkg, obb.target.substringAfterLast('/')).also { f.delete() }
                    }
                    if (viaHost?.success == true) {
                        copied++
                        continue
                    }
                    val hint = if (Build.VERSION.SDK_INT in 30..32) " (Android 11-12 lets installer apps write OBB files only on some devices; use root or copy it another way)" else ""
                    return InstallResult.Failure(InstallError.OBB_COPY_FAILED, "${obb.target}: ${e.message}$hint", host.method, installed = true)
                }
            }
            return InstallResult.Success(pkg, host.method, copied)
        }
    }

    private fun mergeWithInstalled(pkg: String, newOnes: List<Classified>): List<Classified>? {
        val ai = runCatching { app.packageManager.getApplicationInfo(pkg, 0) }.getOrNull() ?: return null
        val newNames = newOnes.map { it.name }.toSet()
        val existing = (listOf(ai.sourceDir) + ai.splitSourceDirs.orEmpty()).map { path ->
            val f = File(path)
            if (!f.canRead()) return null
            val e = FileEntry(f)
            val m = runCatching { ManifestReader.read(e) }.getOrNull() ?: return null
            SplitSelector.classify(ApkCandidate(e, m))
        }.filter { it.name !in newNames }
        if (existing.none { it.kind == SplitKind.BASE }) return null
        return existing + newOnes
    }

    private suspend fun installWithSession(
        host: SessionHost,
        opts: InstallOptions,
        pkg: String,
        chosen: List<Classified>,
        staged: Map<Entry, File>,
        inherit: Boolean,
    ): InstallResult {
        val params = sessionParams(opts, host, pkg, chosen, staged, inherit)
        val label = opts.notificationLabel ?: pkg
        val waiter = Waiter(pkg, false, label, opts.userActionHandler) {
            progress(opts, Stage.WAITING_FOR_USER, 0f)
        }
        val token = Registry.register(app, waiter)
        var sessionId = -1
        var committed = false
        try {
            sessionId = host.createSession(params)
            host.openSession(sessionId).use { session ->
                write(session, chosen, staged, opts)
                session.commit(Registry.sender(app, token))
                committed = true
            }
        } catch (e: Throwable) {
            if (!committed && sessionId > 0) runCatching { host.abandonSession(sessionId) }
            Registry.unregister(app, token)
            throw e
        }
        progress(opts, Stage.INSTALLING, 0f)
        val event = try {
            waiter.result.await()
        } catch (e: CancellationException) {
            runCatching { host.abandonSession(sessionId) }
            throw e
        } finally {
            Registry.unregister(app, token)
        }
        return StatusMapper.toResult(event, pkg, host.method)
    }

    private fun installWithCommands(
        host: CommandHost,
        opts: InstallOptions,
        pkg: String,
        chosen: List<Classified>,
        staged: MutableMap<Entry, File>,
        temp: File,
        inherit: Boolean,
    ): InstallResult {
        val used = HashSet<String>()
        val files = chosen.mapIndexed { i, cl ->
            val entry = cl.candidate.entry
            val file = staged[entry] ?: entry.file ?: stage(entry, temp).also { staged[entry] = it }
            progress(opts, Stage.WRITING, (i + 1f) / chosen.size)
            uniqueName(cl, used) to file
        }
        var flags = InstallFlags.REPLACE_EXISTING
        if (opts.allowDowngrade) flags = flags or InstallFlags.REQUEST_DOWNGRADE
        if (opts.allowTestOnly) flags = flags or InstallFlags.ALLOW_TEST
        if (opts.bypassLowTargetSdkBlock && Build.VERSION.SDK_INT >= 34) flags = flags or InstallFlags.BYPASS_LOW_TARGET_SDK_BLOCK
        progress(opts, Stage.INSTALLING, 0f)
        val r = host.install(pkg, files, inherit, flags) { f -> progress(opts, Stage.INSTALLING, f) }
        return commandResult(r, pkg, host.method)
    }

    private fun commandResult(r: CommandResult, pkg: String, method: Method): InstallResult {
        if (r.success) return InstallResult.Success(pkg, method)
        val event = com.faisel.installkit.internal.StatusEvent(PackageInstaller.STATUS_FAILURE, r.output, pkg, 0)
        return InstallResult.Failure(StatusMapper.error(event), r.output, method, PackageInstaller.STATUS_FAILURE)
    }

    private fun sessionParams(
        opts: InstallOptions,
        host: SessionHost,
        pkg: String,
        chosen: List<Classified>,
        staged: Map<Entry, File>,
        inherit: Boolean,
    ): PackageInstaller.SessionParams {
        val mode = if (inherit) PackageInstaller.SessionParams.MODE_INHERIT_EXISTING else PackageInstaller.SessionParams.MODE_FULL_INSTALL
        val params = PackageInstaller.SessionParams(mode)
        params.setAppPackageName(pkg)
        val sizes = chosen.map { staged[it.candidate.entry]?.length() ?: it.candidate.entry.size }
        if (sizes.all { it >= 0 }) params.setSize(sizes.sum())
        if (Build.VERSION.SDK_INT >= 26) params.setInstallReason(PackageManager.INSTALL_REASON_USER)
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        if (Build.VERSION.SDK_INT >= 33 && opts.packageSource != PackageSourceType.UNSPECIFIED) {
            params.setPackageSource(
                when (opts.packageSource) {
                    PackageSourceType.OTHER -> PackageInstaller.PACKAGE_SOURCE_OTHER
                    PackageSourceType.STORE -> PackageInstaller.PACKAGE_SOURCE_STORE
                    PackageSourceType.LOCAL_FILE -> PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE
                    PackageSourceType.DOWNLOADED_FILE -> PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE
                    PackageSourceType.UNSPECIFIED -> PackageInstaller.PACKAGE_SOURCE_UNSPECIFIED
                }
            )
        }
        if (Build.VERSION.SDK_INT >= 34 && opts.requestUpdateOwnership) params.setRequestUpdateOwnership(true)
        if (host.shellLevel) {
            var flags = InstallFlags.REPLACE_EXISTING
            if (opts.allowDowngrade) flags = flags or InstallFlags.REQUEST_DOWNGRADE
            if (opts.allowTestOnly) flags = flags or InstallFlags.ALLOW_TEST
            if (opts.bypassLowTargetSdkBlock && Build.VERSION.SDK_INT >= 34) flags = flags or InstallFlags.BYPASS_LOW_TARGET_SDK_BLOCK
            host.addInstallFlags(params, flags)
        }
        return params
    }

    private fun write(session: PackageInstaller.Session, chosen: List<Classified>, staged: Map<Entry, File>, opts: InstallOptions) {
        val sizes = chosen.map { staged[it.candidate.entry]?.length() ?: it.candidate.entry.size }
        val total = sizes.sumOf { it.coerceAtLeast(0) }.coerceAtLeast(1)
        val used = HashSet<String>()
        var written = 0L
        val buf = ByteArray(128 * 1024)
        var lastReport = 0L
        chosen.forEachIndexed { i, cl ->
            val name = uniqueName(cl, used)
            val size = sizes[i]
            val stagedFile = staged[cl.candidate.entry]
            val input: InputStream = if (stagedFile != null) FileInputStream(stagedFile) else cl.candidate.entry.open()
            input.use { inp ->
                session.openWrite(name, 0, if (size >= 0) size else -1).use { out ->
                    var count = 0L
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        count += n
                        if (size >= 0 && count > size) throw IOException("${cl.candidate.entry.path} is larger than declared")
                        out.write(buf, 0, n)
                        written += n
                        if (written - lastReport >= 512 * 1024) {
                            lastReport = written
                            val f = written.toFloat() / total
                            runCatching { session.setStagingProgress(f) }
                            progress(opts, Stage.WRITING, f)
                        }
                    }
                    if (size >= 0 && count != size) throw IOException("${cl.candidate.entry.path} is shorter than declared")
                    session.fsync(out)
                }
            }
        }
        progress(opts, Stage.WRITING, 1f)
    }

    private fun uniqueName(cl: Classified, used: MutableSet<String>): String {
        val base = if (cl.name.isEmpty()) "base" else "split_" + cl.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        var name = "$base.apk"
        var n = 2
        while (!used.add(name)) name = "$base-${n++}.apk"
        return name
    }

    private suspend fun runUninstall(packageName: String, opts: UninstallOptions): InstallResult {
        if (!opts.allowSystemApp && Device.isSystemApp(app, packageName)) {
            return InstallResult.Failure(InstallError.SYSTEM_APP_PROTECTED, "$packageName is a system app")
        }
        val host = try {
            resolveHost(opts.method)
        } catch (e: InstallKitException) {
            return InstallResult.Failure(e.error, e.message)
        }
        if (host is CommandHost) {
            val r = host.uninstall(packageName)
            val result = commandResult(r, packageName, host.method)
            if (result is InstallResult.Failure && (r.output.contains("not installed", true) || r.output.contains("Unknown package", true))) {
                return result.copy(error = InstallError.NOT_INSTALLED)
            }
            return result
        }
        if (host !is SessionHost) return InstallResult.Failure(InstallError.METHOD_UNAVAILABLE, "unknown host")
        val waiter = Waiter(packageName, true, opts.notificationLabel ?: packageName, opts.userActionHandler) {}
        val token = Registry.register(app, waiter)
        try {
            host.uninstall(packageName, Registry.sender(app, token))
        } catch (e: CancellationException) {
            Registry.unregister(app, token)
            throw e
        } catch (e: Exception) {
            Registry.unregister(app, token)
            return InstallResult.Failure(
                if (e is SecurityException) InstallError.BLOCKED else InstallError.UNKNOWN,
                e.message ?: e.javaClass.simpleName,
                host.method,
            )
        }
        val event = try {
            waiter.result.await()
        } finally {
            Registry.unregister(app, token)
        }
        val result = StatusMapper.toResult(event, packageName, host.method)
        if (result is InstallResult.Failure) {
            val msg = event.message.orEmpty()
            if (msg.contains("not installed", true) || msg.contains("Unknown package", true) || msg.contains("DELETE_FAILED_INTERNAL_ERROR") && Device.installed(app, packageName) == null) {
                return result.copy(error = InstallError.NOT_INSTALLED)
            }
        }
        return result
    }

    companion object {
        @JvmStatic
        fun takeOrphanResults(context: Context): List<OrphanResult> = Registry.takeOrphans(context.applicationContext)
    }
}
