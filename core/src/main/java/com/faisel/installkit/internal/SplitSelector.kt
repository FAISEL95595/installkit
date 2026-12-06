package com.faisel.installkit.internal

import com.faisel.installkit.InstallError
import com.faisel.installkit.InstallKitException
import com.faisel.installkit.Languages
import com.faisel.installkit.SplitKind
import com.faisel.installkit.SplitSelection

internal data class DeviceSpec(
    val sdk: Int,
    val abis: List<String>,
    val densityDpi: Int,
    val languages: List<String>,
)

internal data class Classified(
    val candidate: ApkCandidate,
    val name: String,
    val kind: SplitKind,
    val qualifier: String?,
    val owner: String?,
)

internal class Selection(
    val all: List<Classified>,
    val chosen: List<Classified>,
    val problems: List<InstallError>,
) {
    val base: Classified? get() = all.firstOrNull { it.kind == SplitKind.BASE }
}

internal object SplitSelector {

    private val ABIS = setOf("armeabi", "armeabi_v7a", "arm64_v8a", "x86", "x86_64", "mips", "mips64", "riscv64")

    private val DENSITIES = mapOf(
        "ldpi" to 120, "mdpi" to 160, "tvdpi" to 213, "hdpi" to 240,
        "xhdpi" to 320, "xxhdpi" to 480, "xxxhdpi" to 640,
    )

    private val LANGUAGE = Regex("^[a-z]{2,3}([_-][a-zA-Z0-9]{2,8})*$")

    fun classify(c: ApkCandidate): Classified {
        val m = c.manifest
        val split = m.split
        if (split.isNullOrEmpty()) return Classified(c, "", SplitKind.BASE, null, null)
        val configIdx = split.indexOf(".config.")
        val owner: String?
        val qualifier: String?
        when {
            split.startsWith("config.") -> {
                owner = m.configForSplit
                qualifier = split.removePrefix("config.")
            }
            configIdx > 0 -> {
                owner = m.configForSplit ?: split.substring(0, configIdx)
                qualifier = split.substring(configIdx + ".config.".length)
            }
            else -> return Classified(c, split, SplitKind.FEATURE, null, split)
        }
        val q = qualifier.lowercase()
        val kind = when {
            q in ABIS -> SplitKind.ABI
            q in DENSITIES -> SplitKind.DENSITY
            q == "nodpi" || q == "anydpi" -> SplitKind.OTHER
            LANGUAGE.matches(q) -> SplitKind.LANGUAGE
            else -> SplitKind.OTHER
        }
        return Classified(c, split, kind, q, owner)
    }

    fun select(apks: List<ApkCandidate>, device: DeviceSpec, selection: SplitSelection, inherit: Boolean): Selection {
        val all = apks.map { classify(it) }
        val bases = all.filter { it.kind == SplitKind.BASE }
        if (!inherit) {
            if (bases.isEmpty()) throw InstallKitException(InstallError.INVALID, "no base APK")
            if (bases.size > 1) throw InstallKitException(InstallError.MULTIPLE_PACKAGES, "more than one base APK")
        }
        val names = all.groupBy { it.name }
        if (names.any { it.key.isNotEmpty() && it.value.size > 1 }) {
            throw InstallKitException(InstallError.INVALID, "duplicate split names")
        }
        val problems = ArrayList<InstallError>()
        val chosen: List<Classified> = when (selection) {
            is SplitSelection.All -> all
            is SplitSelection.Only -> all.filter {
                it.kind == SplitKind.BASE || it.name in selection.names || it.candidate.entry.path in selection.names ||
                    it.candidate.entry.path.substringAfterLast('/') in selection.names
            }
            is SplitSelection.Auto -> auto(all, device, selection.languages, problems)
        }
        if (all.any { it.candidate.manifest.minSdk > device.sdk && it in chosen }) problems.add(InstallError.SDK_TOO_LOW)
        return Selection(all, chosen, problems.distinct())
    }

    private fun auto(all: List<Classified>, device: DeviceSpec, languages: Languages, problems: MutableList<InstallError>): List<Classified> {
        val out = ArrayList<Classified>()
        out.addAll(all.filter { it.kind == SplitKind.BASE || it.kind == SplitKind.FEATURE || it.kind == SplitKind.OTHER })
        val deviceAbis = device.abis.map { it.lowercase().replace('-', '_') }
        val deviceLangs = device.languages.map { normalizeLanguage(it) }.toSet()
        val configs = all.filter { it.kind == SplitKind.ABI || it.kind == SplitKind.DENSITY || it.kind == SplitKind.LANGUAGE }
        for ((_, group) in configs.groupBy { it.owner ?: "" }) {
            val abi = group.filter { it.kind == SplitKind.ABI }
            if (abi.isNotEmpty()) {
                val pick = deviceAbis.firstNotNullOfOrNull { d -> abi.firstOrNull { it.qualifier == d } }
                if (pick != null) out.add(pick) else problems.add(InstallError.NO_MATCHING_ABI)
            }
            val dens = group.filter { it.kind == SplitKind.DENSITY }
            if (dens.isNotEmpty()) {
                val sorted = dens.sortedBy { DENSITIES[it.qualifier] ?: 0 }
                val pick = sorted.firstOrNull { (DENSITIES[it.qualifier] ?: 0) >= device.densityDpi } ?: sorted.last()
                out.add(pick)
            }
            val langs = group.filter { it.kind == SplitKind.LANGUAGE }
            when (languages) {
                Languages.ALL -> out.addAll(langs)
                Languages.DEVICE -> out.addAll(langs.filter { normalizeLanguage(it.qualifier.orEmpty()) in deviceLangs })
            }
        }
        return all.filter { it in out }
    }

    fun normalizeLanguage(tag: String): String {
        val lang = tag.lowercase().split('_', '-').first()
        return when (lang) {
            "iw" -> "he"
            "ji" -> "yi"
            "in" -> "id"
            else -> lang
        }
    }
}
