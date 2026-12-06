package com.faisel.installkit.internal

import com.faisel.installkit.InstallError
import com.faisel.installkit.InstallKitException
import com.faisel.installkit.PackageFormat
import org.json.JSONObject

internal class ApkCandidate(val entry: Entry, val manifest: ApkManifest)

internal class ObbItem(val entry: Entry, val target: String)

internal class Analysis(
    val format: PackageFormat,
    val packageName: String,
    val apks: List<ApkCandidate>,
    val obbs: List<ObbItem>,
)

internal object Analyzer {

    private val SAI_META = setOf("meta.sai_v1.json", "meta.sai_v2.json")

    fun analyze(c: Container): Analysis {
        val whole = c.wholeApk
        if (whole != null) {
            val m = readManifest(whole)
            return Analysis(PackageFormat.APK, m.packageName, listOf(ApkCandidate(whole, m)), emptyList())
        }
        if (c.splitFiles.isNotEmpty()) {
            val apks = c.splitFiles.map { ApkCandidate(it, readManifest(it)) }
            return Analysis(PackageFormat.SPLIT_FILES, samePackage(apks), apks, emptyList())
        }
        val entries = c.zipEntries
        if (entries.isEmpty()) throw InstallKitException(InstallError.UNSUPPORTED_FORMAT, "empty archive")
        val names = entries.map { it.path }
        val apkEntries = entries.filter { it.path.endsWith(".apk", ignoreCase = true) }

        if (names.any { it == "toc.pb" } || apkEntries.any { it.path.startsWith("splits/") }) {
            var chosen = apkEntries.filter { it.path.startsWith("splits/") }
            if (chosen.isEmpty()) chosen = apkEntries.filter { it.path.equals("universal.apk", ignoreCase = true) }
            if (chosen.isEmpty()) throw InstallKitException(InstallError.UNSUPPORTED_FORMAT, "bundletool archive without splits/ or universal.apk")
            val apks = chosen.map { ApkCandidate(it, readManifest(it)) }
            return Analysis(PackageFormat.APKS_BUNDLETOOL, samePackage(apks), apks, emptyList())
        }

        val manifestJson = c.find("manifest.json")
        if (manifestJson != null) return analyzeXapk(c, manifestJson, apkEntries)

        val format = when {
            c.find("info.json") != null -> PackageFormat.APKM
            names.any { it in SAI_META } -> PackageFormat.APKS
            c.displayName?.endsWith(".apks", ignoreCase = true) == true -> PackageFormat.APKS
            c.displayName?.endsWith(".apkm", ignoreCase = true) == true -> PackageFormat.APKM
            else -> PackageFormat.ZIP
        }
        if (apkEntries.isEmpty()) throw InstallKitException(InstallError.UNSUPPORTED_FORMAT, "no APK files in the archive")
        val apks = apkEntries.map { ApkCandidate(it, readManifest(it)) }
        val pkg = samePackage(apks)
        val obbs = entries.filter { it.path.startsWith("Android/obb/", ignoreCase = true) }.map { e ->
            ObbItem(e, ObbPaths.target(e.path, pkg) ?: throw InstallKitException(InstallError.UNSUPPORTED_FORMAT, "bad OBB path ${e.path}"))
        }
        return Analysis(format, pkg, apks, obbs)
    }

    private fun analyzeXapk(c: Container, manifestEntry: Entry, apkEntries: List<Entry>): Analysis {
        val json = try {
            JSONObject(manifestEntry.open().use { String(it.readBytes(), Charsets.UTF_8) }.trimStart('﻿'))
        } catch (e: Exception) {
            throw InstallKitException(InstallError.UNSUPPORTED_FORMAT, "unreadable manifest.json: ${e.message}")
        }
        val splitList = json.optJSONArray("split_apks")
        val chosen = ArrayList<Entry>()
        if (splitList != null && splitList.length() > 0) {
            for (i in 0 until splitList.length()) {
                val file = splitList.optJSONObject(i)?.optString("file").orEmpty()
                if (file.isEmpty()) continue
                val e = c.find(normalize(file)) ?: throw InstallKitException(InstallError.INVALID, "manifest.json lists a missing file: $file")
                if (chosen.none { it.path == e.path }) chosen.add(e)
            }
        } else {
            chosen.addAll(apkEntries.filter { !it.path.contains('/') })
            if (chosen.isEmpty()) chosen.addAll(apkEntries)
        }
        if (chosen.isEmpty()) throw InstallKitException(InstallError.UNSUPPORTED_FORMAT, "no APK files in the XAPK")
        val apks = chosen.map { ApkCandidate(it, readManifest(it)) }
        val pkg = samePackage(apks)
        val declared = json.optString("package_name", "")
        if (declared.isNotEmpty() && declared != pkg) {
            throw InstallKitException(InstallError.INVALID, "manifest.json names $declared but the APKs are $pkg")
        }
        val obbs = LinkedHashMap<String, ObbItem>()
        val expansions = json.optJSONArray("expansions")
        if (expansions != null) {
            for (i in 0 until expansions.length()) {
                val o = expansions.optJSONObject(i) ?: continue
                val file = normalize(o.optString("file", ""))
                val e = c.find(file) ?: throw InstallKitException(InstallError.INVALID, "manifest.json lists a missing OBB: $file")
                val path = o.optString("install_path", "").ifEmpty { o.optString("installPath", "") }.ifEmpty { file }
                val target = ObbPaths.target(normalize(path), pkg)
                    ?: throw InstallKitException(InstallError.UNSUPPORTED_FORMAT, "bad OBB install path $path")
                obbs[target] = ObbItem(e, target)
            }
        }
        c.zipEntries.filter { it.path.startsWith("Android/obb/", ignoreCase = true) }.forEach { e ->
            val target = ObbPaths.target(e.path, pkg)
                ?: throw InstallKitException(InstallError.UNSUPPORTED_FORMAT, "bad OBB path ${e.path}")
            if (!obbs.containsKey(target)) obbs[target] = ObbItem(e, target)
        }
        return Analysis(PackageFormat.XAPK, pkg, apks, obbs.values.toList())
    }

    private fun readManifest(e: Entry): ApkManifest = try {
        ManifestReader.read(e)
    } catch (ex: InstallKitException) {
        throw ex
    } catch (ex: Exception) {
        throw InstallKitException(InstallError.INVALID, "${e.path}: ${ex.message}")
    }

    private fun samePackage(apks: List<ApkCandidate>): String {
        val pkgs = apks.map { it.manifest.packageName }.distinct()
        if (pkgs.size != 1) throw InstallKitException(InstallError.MULTIPLE_PACKAGES, "more than one package: ${pkgs.joinToString()}")
        return pkgs[0]
    }
}

internal object ObbPaths {
    fun target(path: String, pkg: String): String? {
        val p = normalize(path)
        val parts = p.split('/')
        if (parts.size != 4) return null
        if (!parts[0].equals("Android", ignoreCase = true) || !parts[1].equals("obb", ignoreCase = true)) return null
        if (parts[2] != pkg) return null
        val file = parts[3]
        val re = Regex("^(main|patch)\\.[0-9]+\\." + Regex.escape(pkg) + "\\.obb$")
        if (!re.matches(file)) return null
        return "Android/obb/$pkg/$file"
    }
}
