package com.faisel.installkit.internal

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class ApkManifest(
    val packageName: String,
    val versionCode: Long,
    val versionName: String?,
    val split: String?,
    val configForSplit: String?,
    val isFeatureSplit: Boolean,
    val minSdk: Int,
    val targetSdk: Int,
    val testOnly: Boolean,
)

internal object Axml {

    private const val RES_XML_TYPE = 0x0003
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val RES_XML_END_ELEMENT_TYPE = 0x0103

    private const val TYPE_REFERENCE = 0x01
    private const val TYPE_STRING = 0x03
    private const val TYPE_INT_DEC = 0x10
    private const val TYPE_INT_HEX = 0x11
    private const val TYPE_INT_BOOLEAN = 0x12

    private const val ID_VERSION_CODE = 0x0101021b
    private const val ID_VERSION_NAME = 0x0101021c
    private const val ID_MIN_SDK = 0x0101020c
    private const val ID_TARGET_SDK = 0x01010270
    private const val ID_IS_FEATURE_SPLIT = 0x0101055b
    private const val ID_VERSION_CODE_MAJOR = 0x01010576
    private const val ID_TEST_ONLY = 0x01010272

    private class Attr(val name: String, val resId: Int, val type: Int, val data: Int, val text: String?)

    fun parseManifest(bytes: ByteArray): ApkManifest = try {
        parse(bytes)
    } catch (e: IllegalArgumentException) {
        throw e
    } catch (e: RuntimeException) {
        throw IllegalArgumentException("corrupt binary manifest: ${e.javaClass.simpleName}")
    }

    private fun parse(bytes: ByteArray): ApkManifest {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (bytes.size < 8 || u16(buf, 0) != RES_XML_TYPE) throw IllegalArgumentException("not a binary XML manifest")
        val end = minOf(bytes.size.toLong(), u32(buf, 4)).toInt()
        var pos = u16(buf, 2)
        var strings: Array<String?> = emptyArray()
        var resIds = IntArray(0)
        var depth = 0
        var manifestAttrs: List<Attr>? = null
        var sdkAttrs: List<Attr>? = null
        var appAttrs: List<Attr>? = null
        while (pos + 8 <= end) {
            val type = u16(buf, pos)
            val headerSize = u16(buf, pos + 2)
            val size = u32(buf, pos + 4)
            if (size < 8 || headerSize < 8 || headerSize > size || pos + size > end) break
            val chunkSize = size.toInt()
            when (type) {
                RES_STRING_POOL_TYPE -> strings = readStringPool(buf, pos, headerSize, chunkSize)
                RES_XML_RESOURCE_MAP_TYPE -> {
                    val count = ((chunkSize - headerSize) / 4).coerceAtLeast(0)
                    resIds = IntArray(count) { u32(buf, pos + headerSize + it * 4).toInt() }
                }
                RES_XML_START_ELEMENT_TYPE -> {
                    depth++
                    val ext = pos + headerSize
                    val name = str(strings, u32(buf, ext + 4))
                    if ((depth == 1 && name == "manifest") || (depth == 2 && (name == "uses-sdk" || name == "application"))) {
                        val attrs = readAttrs(buf, ext, pos + chunkSize, strings, resIds)
                        when {
                            depth == 1 -> manifestAttrs = attrs
                            name == "uses-sdk" -> if (sdkAttrs == null) sdkAttrs = attrs
                            else -> if (appAttrs == null) appAttrs = attrs
                        }
                    }
                }
                RES_XML_END_ELEMENT_TYPE -> depth--
            }
            pos += chunkSize
        }
        val m = manifestAttrs ?: throw IllegalArgumentException("no <manifest> element")
        val pkg = text(m, "package", 0) ?: throw IllegalArgumentException("no package name")
        val low = int(m, "versionCode", ID_VERSION_CODE) ?: 0
        val major = int(m, "versionCodeMajor", ID_VERSION_CODE_MAJOR) ?: 0
        val version = (major.toLong() shl 32) or (low.toLong() and 0xffffffffL)
        val sdk = sdkAttrs.orEmpty()
        val minSdk = int(sdk, "minSdkVersion", ID_MIN_SDK) ?: 1
        val targetSdk = int(sdk, "targetSdkVersion", ID_TARGET_SDK) ?: minSdk
        val split = text(m, "split", 0)?.takeIf { it.isNotEmpty() }
        return ApkManifest(
            packageName = pkg,
            versionCode = version,
            versionName = text(m, "versionName", ID_VERSION_NAME),
            split = split,
            configForSplit = text(m, "configForSplit", 0)?.takeIf { it.isNotEmpty() },
            isFeatureSplit = bool(m, "isFeatureSplit", ID_IS_FEATURE_SPLIT) ?: false,
            minSdk = minSdk,
            targetSdk = targetSdk,
            testOnly = bool(appAttrs.orEmpty(), "testOnly", ID_TEST_ONLY) ?: false,
        )
    }

    private fun find(attrs: List<Attr>, name: String, resId: Int): Attr? =
        attrs.firstOrNull { resId != 0 && it.resId == resId } ?: attrs.firstOrNull { it.name == name }

    private fun text(attrs: List<Attr>, name: String, resId: Int): String? {
        val a = find(attrs, name, resId) ?: return null
        return when (a.type) {
            TYPE_STRING -> a.text
            TYPE_INT_DEC -> a.data.toString()
            TYPE_INT_HEX -> a.data.toString()
            TYPE_REFERENCE -> null
            else -> a.text
        }
    }

    private fun int(attrs: List<Attr>, name: String, resId: Int): Int? {
        val a = find(attrs, name, resId) ?: return null
        return when (a.type) {
            TYPE_INT_DEC, TYPE_INT_HEX -> a.data
            TYPE_STRING -> a.text?.trim()?.toIntOrNull()
            else -> null
        }
    }

    private fun bool(attrs: List<Attr>, name: String, resId: Int): Boolean? {
        val a = find(attrs, name, resId) ?: return null
        return when (a.type) {
            TYPE_INT_BOOLEAN, TYPE_INT_DEC, TYPE_INT_HEX -> a.data != 0
            TYPE_STRING -> a.text?.trim()?.equals("true", ignoreCase = true)
            else -> null
        }
    }

    private fun readAttrs(buf: ByteBuffer, ext: Int, limit: Int, strings: Array<String?>, resIds: IntArray): List<Attr> {
        if (ext + 20 > limit) return emptyList()
        val start = u16(buf, ext + 8)
        val attrSize = u16(buf, ext + 10)
        val count = u16(buf, ext + 12)
        if (attrSize < 20) return emptyList()
        val out = ArrayList<Attr>(count)
        for (i in 0 until count) {
            val a = ext + start + i * attrSize
            if (a + 20 > limit) break
            val nameIdx = u32(buf, a + 4)
            val raw = u32(buf, a + 8)
            val dataType = buf.get(a + 15).toInt() and 0xff
            val data = u32(buf, a + 16).toInt()
            val resId = if (nameIdx < resIds.size) resIds[nameIdx.toInt()] else 0
            val text = when {
                dataType == TYPE_STRING -> str(strings, data.toLong() and 0xffffffffL) ?: str(strings, raw)
                raw != 0xffffffffL -> str(strings, raw)
                else -> null
            }
            out.add(Attr(str(strings, nameIdx) ?: "", resId, dataType, data, text))
        }
        return out
    }

    private fun readStringPool(buf: ByteBuffer, pos: Int, headerSize: Int, chunkSize: Int): Array<String?> {
        val count = u32(buf, pos + 8).toInt()
        val flags = u32(buf, pos + 16).toInt()
        val stringsStart = u32(buf, pos + 20).toInt()
        val limit = pos + chunkSize
        if (count < 0 || count > 1_000_000 || pos + headerSize + count * 4L > limit) return emptyArray()
        val utf8 = flags and 0x100 != 0
        return Array(count) { i ->
            runCatching {
                val off = u32(buf, pos + headerSize + i * 4).toInt()
                val s = pos + stringsStart + off
                if (utf8) readUtf8(buf, s, limit) else readUtf16(buf, s, limit)
            }.getOrNull()
        }
    }

    private fun readUtf8(buf: ByteBuffer, start: Int, limit: Int): String? {
        var p = start
        val b0 = buf.get(p).toInt() and 0xff
        p += if (b0 and 0x80 != 0) 2 else 1
        val c0 = buf.get(p).toInt() and 0xff
        val len: Int
        if (c0 and 0x80 != 0) {
            len = ((c0 and 0x7f) shl 8) or (buf.get(p + 1).toInt() and 0xff)
            p += 2
        } else {
            len = c0
            p += 1
        }
        if (p + len > limit) return null
        val bytes = ByteArray(len)
        for (i in 0 until len) bytes[i] = buf.get(p + i)
        return String(bytes, Charsets.UTF_8)
    }

    private fun readUtf16(buf: ByteBuffer, start: Int, limit: Int): String? {
        var p = start
        val c0 = u16(buf, p)
        val len: Int
        if (c0 and 0x8000 != 0) {
            len = ((c0 and 0x7fff) shl 16) or u16(buf, p + 2)
            p += 4
        } else {
            len = c0
            p += 2
        }
        if (len < 0 || p + len * 2L > limit) return null
        val chars = CharArray(len) { buf.getShort(p + it * 2).toInt().toChar() }
        return String(chars)
    }

    private fun str(strings: Array<String?>, index: Long): String? =
        if (index in 0 until strings.size) strings[index.toInt()] else null

    private fun u16(buf: ByteBuffer, pos: Int): Int = buf.getShort(pos).toInt() and 0xffff

    private fun u32(buf: ByteBuffer, pos: Int): Long = buf.getInt(pos).toLong() and 0xffffffffL
}
