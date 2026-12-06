package com.faisel.installkit.internal

import com.faisel.installkit.InstallError
import com.faisel.installkit.InstallKitException
import com.faisel.installkit.Languages
import com.faisel.installkit.PackageFormat
import com.faisel.installkit.SplitKind
import com.faisel.installkit.SplitSelection
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FormatsTest {

    private val pkg = "com.faisel.installkit.fixture"
    private val tmp: File = Files.createTempDirectory("ik").toFile()

    @After
    fun cleanup() {
        tmp.deleteRecursively()
    }

    private fun fx(name: String): File = File(javaClass.classLoader!!.getResource("fixtures/$name")!!.toURI())

    private fun zip(name: String, entries: List<Pair<String, ByteArray>>, stored: Boolean = false): File {
        val f = File(tmp, name)
        ZipOutputStream(f.outputStream()).use { z ->
            for ((path, data) in entries) {
                val e = ZipEntry(path)
                if (stored) {
                    e.method = ZipEntry.STORED
                    e.size = data.size.toLong()
                    e.compressedSize = data.size.toLong()
                    e.crc = java.util.zip.CRC32().also { it.update(data) }.value
                }
                z.putNextEntry(e)
                z.write(data)
                z.closeEntry()
            }
        }
        return f
    }

    private fun apk(name: String): ByteArray = fx(name).readBytes()

    private val device = DeviceSpec(sdk = 34, abis = listOf("arm64-v8a", "armeabi-v7a", "armeabi"), densityDpi = 440, languages = listOf("iw", "en"))

    private fun allSplits(prefix: String = "") = listOf(
        "${prefix}base.apk" to apk("base-v3.apk"),
        "${prefix}split_config.arm64_v8a.apk" to apk("split_config.arm64_v8a.apk"),
        "${prefix}split_config.armeabi_v7a.apk" to apk("split_config.armeabi_v7a.apk"),
        "${prefix}split_config.x86_64.apk" to apk("split_config.x86_64.apk"),
        "${prefix}split_config.hdpi.apk" to apk("split_config.hdpi.apk"),
        "${prefix}split_config.xxhdpi.apk" to apk("split_config.xxhdpi.apk"),
        "${prefix}split_config.en.apk" to apk("split_config.en.apk"),
        "${prefix}split_config.iw.apk" to apk("split_config.iw.apk"),
        "${prefix}split_config.fr.apk" to apk("split_config.fr.apk"),
        "${prefix}split_extra.apk" to apk("split_extra.apk"),
        "${prefix}split_extra.config.arm64_v8a.apk" to apk("split_extra.config.arm64_v8a.apk"),
        "${prefix}split_extra.config.x86_64.apk" to apk("split_extra.config.x86_64.apk"),
    )

    private fun expectError(error: InstallError, block: () -> Unit) {
        try {
            block()
            fail("expected $error")
        } catch (e: InstallKitException) {
            assertEquals(e.message, error, e.error)
        }
    }

    @Test
    fun parsesBaseManifest() {
        val m = ManifestReader.read(FileEntry(fx("base-v3.apk")))
        assertEquals(pkg, m.packageName)
        assertEquals(3L, m.versionCode)
        assertEquals("3.0", m.versionName)
        assertEquals(21, m.minSdk)
        assertEquals(34, m.targetSdk)
        assertNull(m.split)
        assertFalse(m.isFeatureSplit)
    }

    @Test
    fun parsesSplitManifests() {
        val feature = ManifestReader.read(FileEntry(fx("split_extra.apk")))
        assertEquals("extra", feature.split)
        assertTrue(feature.isFeatureSplit)
        val cfg = ManifestReader.read(FileEntry(fx("split_extra.config.arm64_v8a.apk")))
        assertEquals("extra.config.arm64_v8a", cfg.split)
        assertEquals("extra", cfg.configForSplit)
    }

    @Test
    fun plainApkIsDetected() {
        Container.ofFile(fx("base-v3.apk")).use { c ->
            val a = Analyzer.analyze(c)
            assertEquals(PackageFormat.APK, a.format)
            assertEquals(1, a.apks.size)
            assertEquals(pkg, a.packageName)
        }
    }

    @Test
    fun autoSelectionPicksDeviceSplits() {
        Container.ofFile(zip("app.apks", allSplits() + ("meta.sai_v2.json" to "{}".toByteArray()))).use { c ->
            val a = Analyzer.analyze(c)
            assertEquals(PackageFormat.APKS, a.format)
            val s = SplitSelector.select(a.apks, device, SplitSelection.Auto(), false)
            val names = s.chosen.map { it.name }.toSet()
            assertEquals(setOf("", "config.arm64_v8a", "config.xxhdpi", "config.en", "config.iw", "extra", "extra.config.arm64_v8a"), names)
            assertTrue(s.problems.isEmpty())
        }
    }

    @Test
    fun densityAndLanguageRules() {
        Container.ofFile(zip("app.zip", allSplits("nested/dir/"))).use { c ->
            val a = Analyzer.analyze(c)
            assertEquals(PackageFormat.ZIP, a.format)
            val low = SplitSelector.select(a.apks, device.copy(densityDpi = 120), SplitSelection.Auto(), false)
            assertTrue(low.chosen.any { it.name == "config.hdpi" })
            val high = SplitSelector.select(a.apks, device.copy(densityDpi = 700), SplitSelection.Auto(), false)
            assertTrue(high.chosen.any { it.name == "config.xxhdpi" })
            val langs = SplitSelector.select(a.apks, device, SplitSelection.Auto(Languages.ALL), false)
            assertEquals(3, langs.chosen.count { it.kind == SplitKind.LANGUAGE })
            val hebrewOnly = SplitSelector.select(a.apks, device.copy(languages = listOf("he")), SplitSelection.Auto(), false)
            assertEquals(listOf("config.iw"), hebrewOnly.chosen.filter { it.kind == SplitKind.LANGUAGE }.map { it.name })
            val only = SplitSelector.select(a.apks, device, SplitSelection.Only(setOf("config.fr")), false)
            assertEquals(setOf("", "config.fr"), only.chosen.map { it.name }.toSet())
            val x86 = SplitSelector.select(a.apks, device.copy(abis = listOf("x86_64", "x86")), SplitSelection.Auto(), false)
            assertTrue(x86.chosen.any { it.name == "config.x86_64" })
            assertTrue(x86.chosen.any { it.name == "extra.config.x86_64" })
        }
    }

    @Test
    fun noMatchingAbiIsReported() {
        Container.ofFile(zip("app.apkm", allSplits() + ("info.json" to "{\"pname\":\"$pkg\"}".toByteArray()))).use { c ->
            val a = Analyzer.analyze(c)
            assertEquals(PackageFormat.APKM, a.format)
            val s = SplitSelector.select(a.apks, device.copy(abis = listOf("riscv64")), SplitSelection.Auto(), false)
            assertTrue(InstallError.NO_MATCHING_ABI in s.problems)
        }
    }

    @Test
    fun xapkWithObb() {
        val obb = "Android/obb/$pkg/main.3.$pkg.obb"
        val manifest = """
            {"xapk_version":2,"package_name":"$pkg","version_code":"3",
             "split_apks":[{"file":"base.apk","id":"base"},{"file":"split_config.arm64_v8a.apk","id":"config.arm64_v8a"}],
             "expansions":[{"file":"$obb","install_location":"EXTERNAL_STORAGE","install_path":"$obb"}]}
        """.trimIndent()
        val f = zip("app.xapk", listOf(
            "manifest.json" to manifest.toByteArray(),
            "base.apk" to apk("base-v3.apk"),
            "split_config.arm64_v8a.apk" to apk("split_config.arm64_v8a.apk"),
            "split_config.x86.apk" to apk("split_config.x86.apk"),
            obb to ByteArray(1000) { 7 },
        ))
        Container.ofFile(f).use { c ->
            val a = Analyzer.analyze(c)
            assertEquals(PackageFormat.XAPK, a.format)
            assertEquals(2, a.apks.size)
            assertEquals(listOf(obb), a.obbs.map { it.target })
        }
    }

    @Test
    fun xapkRejectsEscapingObbPath() {
        val manifest = """
            {"package_name":"$pkg","split_apks":[{"file":"base.apk","id":"base"}],
             "expansions":[{"file":"x.obb","install_path":"Android/obb/$pkg/../../../Download/evil.sh"}]}
        """.trimIndent()
        val f = zip("bad.xapk", listOf("manifest.json" to manifest.toByteArray(), "base.apk" to apk("base-v3.apk"), "x.obb" to ByteArray(3)))
        Container.ofFile(f).use { c -> expectError(InstallError.UNSUPPORTED_FORMAT) { Analyzer.analyze(c) } }
    }

    @Test
    fun xapkRejectsObbForOtherPackage() {
        val other = "Android/obb/com.victim/main.1.com.victim.obb"
        val f = zip("bad2.xapk", listOf(
            "manifest.json" to "{\"package_name\":\"$pkg\"}".toByteArray(),
            "base.apk" to apk("base-v3.apk"),
            other to ByteArray(3),
        ))
        Container.ofFile(f).use { c -> expectError(InstallError.UNSUPPORTED_FORMAT) { Analyzer.analyze(c) } }
    }

    @Test
    fun bundletoolLayoutUsesSplitsOnly() {
        val f = zip("bt.apks", listOf(
            "toc.pb" to byteArrayOf(10, 0),
            "splits/base-master.apk" to apk("base-v3.apk"),
            "splits/base-arm64_v8a.apk" to apk("split_config.arm64_v8a.apk"),
            "splits/base-xxhdpi.apk" to apk("split_config.xxhdpi.apk"),
            "standalones/standalone-arm64_v8a_xxhdpi.apk" to apk("base-v4.apk"),
        ), stored = true)
        Container.ofFile(f).use { c ->
            val a = Analyzer.analyze(c)
            assertEquals(PackageFormat.APKS_BUNDLETOOL, a.format)
            assertEquals(3, a.apks.size)
            assertTrue(a.apks.none { it.entry.path.startsWith("standalones/") })
        }
    }

    @Test
    fun mixedPackagesAreRejected() {
        val f = zip("mixed.zip", listOf("a.apk" to apk("base-v3.apk"), "b.apk" to apk("other-package.apk")))
        Container.ofFile(f).use { c -> expectError(InstallError.MULTIPLE_PACKAGES) { Analyzer.analyze(c) } }
    }

    @Test
    fun twoBasesAreRejected() {
        val f = zip("twice.zip", listOf("a.apk" to apk("base-v3.apk"), "b.apk" to apk("base-v4.apk")))
        Container.ofFile(f).use { c ->
            val a = Analyzer.analyze(c)
            expectError(InstallError.MULTIPLE_PACKAGES) { SplitSelector.select(a.apks, device, SplitSelection.Auto(), false) }
        }
    }

    @Test
    fun splitsWithoutBaseNeedInheritMode() {
        val f = zip("lang.zip", listOf("split_config.fr.apk" to apk("split_config.fr.apk")))
        Container.ofFile(f).use { c ->
            val a = Analyzer.analyze(c)
            expectError(InstallError.INVALID) { SplitSelector.select(a.apks, device, SplitSelection.All, false) }
            val s = SplitSelector.select(a.apks, device, SplitSelection.All, true)
            assertEquals(listOf("config.fr"), s.chosen.map { it.name })
        }
    }

    @Test
    fun archiveWithoutApksIsUnsupported() {
        val f = zip("docs.zip", listOf("readme.txt" to "hi".toByteArray()))
        Container.ofFile(f).use { c -> expectError(InstallError.UNSUPPORTED_FORMAT) { Analyzer.analyze(c) } }
    }

    @Test
    fun brokenApkIsInvalid() {
        val f = zip("broken.zip", listOf("base.apk" to "not a zip".toByteArray()))
        Container.ofFile(f).use { c -> expectError(InstallError.INVALID) { Analyzer.analyze(c) } }
    }

    @Test
    fun splitFileList() {
        val c = Container.ofSplits(listOf(FileEntry(fx("base-v3.apk")), FileEntry(fx("split_config.en.apk"))))
        val a = Analyzer.analyze(c)
        assertEquals(PackageFormat.SPLIT_FILES, a.format)
        assertEquals(2, a.apks.size)
    }

    @Test
    fun obbPathRules() {
        assertEquals("Android/obb/$pkg/main.3.$pkg.obb", ObbPaths.target("Android/obb/$pkg/main.3.$pkg.obb", pkg))
        assertEquals("Android/obb/$pkg/patch.12.$pkg.obb", ObbPaths.target("/Android/obb/$pkg/patch.12.$pkg.obb", pkg))
        assertNull(ObbPaths.target("Android/obb/$pkg/../x/main.3.$pkg.obb", pkg))
        assertNull(ObbPaths.target("Android/obb/$pkg/main.3.other.obb", pkg))
        assertNull(ObbPaths.target("Android/data/$pkg/main.3.$pkg.obb", pkg))
        assertNull(ObbPaths.target("Android/obb/$pkg/sub/main.3.$pkg.obb", pkg))
        assertNull(ObbPaths.target("Android/obb/${pkg}x/main.3.$pkg.obb", pkg))
    }

    @Test
    fun corruptManifestBytesDoNotCrash() {
        val good = ManifestReader.bytes(FileEntry(fx("base-v3.apk")))
        val rnd = java.util.Random(1)
        repeat(3000) {
            val b = good.copyOf()
            repeat(8) { b[rnd.nextInt(b.size)] = rnd.nextInt(256).toByte() }
            try {
                Axml.parseManifest(b)
            } catch (_: IllegalArgumentException) {
            }
        }
    }
}
