package com.faisel.installkit.internal

import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

internal interface Entry {
    val path: String
    val size: Long
    fun open(): InputStream
    val file: File? get() = null
}

internal class FileEntry(override val file: File, override val path: String = file.name) : Entry {
    override val size: Long get() = file.length()
    override fun open(): InputStream = FileInputStream(file)
}

internal class StreamEntry(
    override val path: String,
    override val size: Long,
    private val opener: () -> InputStream,
) : Entry {
    override fun open(): InputStream = opener()
}

internal class ZipEntryRef(private val zip: ZipFile, private val entry: ZipEntry) : Entry {
    override val path: String = normalize(entry.name)
    override val size: Long = entry.size
    override fun open(): InputStream = zip.getInputStream(entry)
}

internal class Container(
    val displayName: String?,
    val wholeApk: Entry?,
    val zipEntries: List<Entry>,
    val splitFiles: List<Entry>,
    private val closeables: List<Closeable>,
) : Closeable {

    fun find(path: String): Entry? = zipEntries.firstOrNull { it.path.equals(path, ignoreCase = true) }

    override fun close() {
        closeables.forEach { runCatching { it.close() } }
    }

    companion object {
        fun ofZipFile(zip: ZipFile, name: String?, whole: Entry, extra: List<Closeable> = emptyList()): Container {
            val all = zip.entries().toList().filter { !it.isDirectory }
            val isApk = all.any { normalize(it.name) == "AndroidManifest.xml" }
            return if (isApk) {
                Container(name, whole, emptyList(), emptyList(), listOf(zip) + extra)
            } else {
                Container(name, null, all.map { ZipEntryRef(zip, it) }, emptyList(), listOf(zip) + extra)
            }
        }

        fun ofFile(file: File): Container = ofZipFile(ZipFile(file), file.name, FileEntry(file))

        fun ofSplits(entries: List<Entry>, extra: List<Closeable> = emptyList()): Container =
            Container(null, null, emptyList(), entries, extra)
    }
}

internal fun normalize(name: String): String = name.replace('\\', '/').trimStart('/')

internal object ManifestReader {
    private const val LIMIT = 16 * 1024 * 1024

    fun read(entry: Entry): ApkManifest = Axml.parseManifest(bytes(entry))

    fun bytes(entry: Entry): ByteArray {
        val f = entry.file
        if (f != null) {
            runCatching {
                ZipFile(f).use { z ->
                    val e = z.getEntry("AndroidManifest.xml")
                    if (e != null) return z.getInputStream(e).use { readLimited(it) }
                }
            }
        }
        ZipInputStream(entry.open().buffered()).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                if (normalize(e.name) == "AndroidManifest.xml") return readLimited(zin)
            }
        }
        throw IllegalArgumentException("AndroidManifest.xml not found in ${entry.path}")
    }

    private fun readLimited(input: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > LIMIT) throw IllegalArgumentException("manifest too large")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
