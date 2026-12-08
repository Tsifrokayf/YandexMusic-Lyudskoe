package ru.tsifrokayf.lyudskoe.manager.patch

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-Kotlin surgical binary patcher for AndroidManifest.xml (AXML), adaptive icon XMLs,
 * and resources.arsc (ResTable). Works on ANY version of Yandex Music without apktool or aapt2.
 */
object BinaryXmlResourcePatcher {

    private val EXPORTED_FALSE_COMPONENTS = setOf(
        "com.yandex.passport.internal.authsdk.AuthSdkProvider",
        "com.yandex.passport.internal.sso.SsoContentProvider",
        "com.yandex.passport.internal.sso.announcing.SsoAnnouncingReceiver",
        "io.appmetrica.analytics.internal.PreloadInfoContentProvider"
    )

    private data class PoolString(val charLen: Int, val raw: ByteArray)

    private data class StringPool(
        val flags: Int,
        val isUtf8: Boolean,
        val strings: MutableList<PoolString>,
        val styleCount: Int,
        val styleOffsets: IntArray,
        val stylesBlob: ByteArray
    )

    private fun readU16(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)

    private fun readU32(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8) or
            ((buf[off + 2].toInt() and 0xFF) shl 16) or
            ((buf[off + 3].toInt() and 0xFF) shl 24)

    private fun writeU16(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
    }

    private fun writeU32(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    private fun putU32(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun readUtf8Len(buf: ByteArray, pos: Int): Pair<Int, Int> {
        val b = buf[pos].toInt() and 0xFF
        return if ((b and 0x80) != 0) {
            (((b and 0x7F) shl 8) or (buf[pos + 1].toInt() and 0xFF)) to (pos + 2)
        } else {
            b to (pos + 1)
        }
    }

    private fun writeUtf8Len(out: ByteArrayOutputStream, v: Int) {
        if (v > 0x7F) {
            out.write(0x80 or ((v ushr 8) and 0x7F))
            out.write(v and 0xFF)
        } else {
            out.write(v)
        }
    }

    private fun readUtf16Len(buf: ByteArray, pos: Int): Pair<Int, Int> {
        val v = readU16(buf, pos)
        return if ((v and 0x8000) != 0) {
            val low = readU16(buf, pos + 2)
            (((v and 0x7FFF) shl 16) or low) to (pos + 4)
        } else {
            v to (pos + 2)
        }
    }

    private fun writeUtf16Len(out: ByteArrayOutputStream, v: Int) {
        if (v > 0x7FFF) {
            writeU16(out, 0x8000 or ((v ushr 16) and 0x7FFF))
            writeU16(out, v and 0xFFFF)
        } else {
            writeU16(out, v)
        }
    }

    private fun parseStringPool(chunk: ByteArray): StringPool {
        val ct = readU16(chunk, 0)
        val chs = readU16(chunk, 2)
        require(ct == 0x0001 && chs == 28) { "Not a ResStringPool chunk: type=0x${ct.toString(16)}" }

        val strCount = readU32(chunk, 8)
        val styleCount = readU32(chunk, 12)
        val flags = readU32(chunk, 16)
        val stringsStart = readU32(chunk, 20)
        val stylesStart = readU32(chunk, 24)
        val isUtf8 = (flags and 0x100) != 0

        val offsets = IntArray(strCount) { i -> readU32(chunk, 28 + i * 4) }
        val styleOffsets = IntArray(styleCount) { i -> readU32(chunk, 28 + strCount * 4 + i * 4) }

        val strings = ArrayList<PoolString>(strCount)
        for (off in offsets) {
            var p = stringsStart + off
            if (isUtf8) {
                val (utf16Len, p1) = readUtf8Len(chunk, p)
                val (byteLen, p2) = readUtf8Len(chunk, p1)
                strings.add(PoolString(utf16Len, chunk.copyOfRange(p2, p2 + byteLen)))
            } else {
                val (charLen, p1) = readUtf16Len(chunk, p)
                strings.add(PoolString(charLen, chunk.copyOfRange(p1, p1 + charLen * 2)))
            }
        }
        val stylesBlob = if (styleCount > 0 && stylesStart < chunk.size) {
            chunk.copyOfRange(stylesStart, chunk.size)
        } else {
            ByteArray(0)
        }
        return StringPool(flags, isUtf8, strings, styleCount, styleOffsets, stylesBlob)
    }

    private fun decodePoolString(pool: StringPool, item: PoolString): String =
        if (pool.isUtf8) String(item.raw, Charsets.UTF_8) else String(item.raw, Charsets.UTF_16LE)

    private fun encodePoolString(pool: StringPool, text: String): PoolString =
        if (pool.isUtf8) {
            val utf8 = text.toByteArray(Charsets.UTF_8)
            val utf16Len = text.length // Java String length == UTF-16 code units
            PoolString(utf16Len, utf8)
        } else {
            val utf16 = text.toByteArray(Charsets.UTF_16LE)
            PoolString(utf16.size / 2, utf16)
        }

    private fun buildStringPool(pool: StringPool): ByteArray {
        val strData = ByteArrayOutputStream()
        val offsets = IntArray(pool.strings.size)
        for ((i, item) in pool.strings.withIndex()) {
            offsets[i] = strData.size()
            if (pool.isUtf8) {
                writeUtf8Len(strData, item.charLen)
                writeUtf8Len(strData, item.raw.size)
                strData.write(item.raw)
                strData.write(0)
            } else {
                writeUtf16Len(strData, item.charLen)
                strData.write(item.raw)
                strData.write(0)
                strData.write(0)
            }
        }
        while (strData.size() % 4 != 0) strData.write(0)
        val strBytes = strData.toByteArray()

        val headerSize = 28
        val stringsStart = headerSize + pool.strings.size * 4 + pool.styleCount * 4
        val stylesStart = if (pool.styleCount > 0) stringsStart + strBytes.size else 0
        var totalSize = stringsStart + strBytes.size + pool.stylesBlob.size
        val pad = (4 - (totalSize % 4)) % 4
        totalSize += pad

        val out = ByteArrayOutputStream(totalSize)
        writeU16(out, 0x0001)
        writeU16(out, headerSize)
        writeU32(out, totalSize)
        writeU32(out, pool.strings.size)
        writeU32(out, pool.styleCount)
        writeU32(out, pool.flags)
        writeU32(out, stringsStart)
        writeU32(out, stylesStart)
        for (o in offsets) writeU32(out, o)
        for (so in pool.styleOffsets) writeU32(out, so)
        out.write(strBytes)
        out.write(pool.stylesBlob)
        repeat(pad) { out.write(0) }
        return out.toByteArray()
    }

    /**
     * Patches AndroidManifest.xml (binary AXML) on any Yandex Music version:
     *  - Renames com.yandex.permission.READ_CREDENTIALS -> .uncensored
     *  - Sets android:exported="false" on Passport/AppMetrica conflict providers/receivers
     */
    fun patchManifest(origManifest: ByteArray): ByteArray {
        val topType = readU16(origManifest, 0)
        val topHdr = readU16(origManifest, 2)
        require(topType == 0x0003 && topHdr == 8) { "Invalid AXML header" }

        val spOff = 8
        val spSz = readU32(origManifest, spOff + 4)
        val pool = parseStringPool(origManifest.copyOfRange(spOff, spOff + spSz))

        for (i in pool.strings.indices) {
            if (decodePoolString(pool, pool.strings[i]) == "com.yandex.permission.READ_CREDENTIALS") {
                pool.strings[i] = encodePoolString(pool, "com.yandex.permission.READ_CREDENTIALS.uncensored")
            }
        }

        val newSp = buildStringPool(pool)
        val rest = origManifest.copyOfRange(spOff + spSz, origManifest.size)

        var nameStrIdx = -1
        var exportedStrIdx = -1
        var pos = 0
        while (pos + 8 <= rest.size) {
            val ct = readU16(rest, pos)
            val chs = readU16(rest, pos + 2)
            val csz = readU32(rest, pos + 4)
            if (csz <= 0 || pos + csz > rest.size) break

            if (ct == 0x0180) { // RES_XML_RESOURCE_MAP_TYPE
                val count = (csz - chs) / 4
                for (i in 0 until count) {
                    val rid = readU32(rest, pos + chs + i * 4)
                    if (rid == 0x01010003) nameStrIdx = i
                    else if (rid == 0x01010010) exportedStrIdx = i
                }
            } else if (ct == 0x0102) { // RES_XML_START_ELEMENT_TYPE
                val attrStart = readU16(rest, pos + 24)
                val attrSize = readU16(rest, pos + 26)
                val attrCount = readU16(rest, pos + 28)
                val baseAttr = pos + chs + attrStart
                var compName: String? = null
                var exportedAttrOff = -1
                for (ai in 0 until attrCount) {
                    val aoff = baseAttr + ai * attrSize
                    val aName = readU32(rest, aoff + 4)
                    val aRaw = readU32(rest, aoff + 8)
                    if (aName == nameStrIdx && aRaw in pool.strings.indices) {
                        compName = decodePoolString(pool, pool.strings[aRaw])
                    } else if (aName == exportedStrIdx) {
                        exportedAttrOff = aoff
                    }
                }
                if (compName != null && compName in EXPORTED_FALSE_COMPONENTS && exportedAttrOff >= 0) {
                    putU32(rest, exportedAttrOff + 16, 0) // android:exported = false
                }
            }
            pos += csz
        }

        val total = 8 + newSp.size + rest.size
        val out = ByteArrayOutputStream(total)
        writeU16(out, 0x0003)
        writeU16(out, 8)
        writeU32(out, total)
        out.write(newSp)
        out.write(rest)
        return out.toByteArray()
    }

    /**
     * Patches resources.arsc global string pool on any Yandex Music version:
     *  - com.yandex.passport -> com.yandex.passport.wl.lyudskoe
     *  - res/drawable/ic_launcher_foreground.xml -> res/drawable/ic_launcher_foreground.png
     * Preserves all split tables and package resource IDs 100% untouched.
     */
    fun patchResourcesArsc(origArsc: ByteArray): Pair<ByteArray, List<String>> {
        val topType = readU16(origArsc, 0)
        val topHdr = readU16(origArsc, 2)
        val pkgCount = readU32(origArsc, 8)
        require(topType == 0x0002 && topHdr == 12) { "Invalid resources.arsc header" }

        val gspOff = 12
        val gspSz = readU32(origArsc, gspOff + 4)
        val gpool = parseStringPool(origArsc.copyOfRange(gspOff, gspOff + gspSz))

        val replacedFgPaths = LinkedHashSet<String>()
        for (i in gpool.strings.indices) {
            val s = decodePoolString(gpool, gpool.strings[i])
            if (s == "com.yandex.passport") {
                gpool.strings[i] = encodePoolString(gpool, "com.yandex.passport.wl.lyudskoe")
            } else if (s.startsWith("res/") && s.endsWith("/ic_launcher_foreground.xml")) {
                val pngPath = s.removeSuffix(".xml") + ".png"
                gpool.strings[i] = encodePoolString(gpool, pngPath)
                replacedFgPaths.add(pngPath)
            }
        }

        val newGsp = buildStringPool(gpool)
        val tail = origArsc.copyOfRange(gspOff + gspSz, origArsc.size)
        val newTotal = 12 + newGsp.size + tail.size

        val out = ByteArrayOutputStream(newTotal)
        writeU16(out, 0x0002)
        writeU16(out, 12)
        writeU32(out, newTotal)
        writeU32(out, pkgCount)
        out.write(newGsp)
        out.write(tail)
        return out.toByteArray() to replacedFgPaths.toList()
    }

    /**
     * Removes <monochrome> element from an adaptive-icon binary XML (mipmap-anydpi-v26/ic_launcher*.xml)
     * while preserving the target APK's exact @drawable/ic_launcher_background & foreground resource IDs.
     */
    fun stripMonochromeFromAdaptiveIcon(origXml: ByteArray): ByteArray {
        val topType = readU16(origXml, 0)
        val topHdr = readU16(origXml, 2)
        if (topType != 0x0003 || topHdr != 8) return origXml

        val spOff = 8
        val spSz = readU32(origXml, spOff + 4)
        val pool = parseStringPool(origXml.copyOfRange(spOff, spOff + spSz))
        val monoIdx = pool.strings.indexOfFirst { decodePoolString(pool, it) == "monochrome" }
        if (monoIdx < 0) return origXml

        val outBody = ByteArrayOutputStream()
        outBody.write(origXml, spOff, spSz)

        var pos = spOff + spSz
        var skipDepth = 0
        while (pos + 8 <= origXml.size) {
            val ct = readU16(origXml, pos)
            val csz = readU32(origXml, pos + 4)
            if (csz <= 0 || pos + csz > origXml.size) break

            if (ct == 0x0102) { // START_ELEMENT
                val elemNameIdx = readU32(origXml, pos + 20)
                if (elemNameIdx == monoIdx) {
                    skipDepth++
                    pos += csz
                    continue
                }
            } else if (ct == 0x0103) { // END_ELEMENT
                val elemNameIdx = readU32(origXml, pos + 20)
                if (elemNameIdx == monoIdx && skipDepth > 0) {
                    skipDepth--
                    pos += csz
                    continue
                }
            }
            if (skipDepth == 0) {
                outBody.write(origXml, pos, csz)
            }
            pos += csz
        }

        val body = outBody.toByteArray()
        val total = 8 + body.size
        val out = ByteArrayOutputStream(total)
        writeU16(out, 0x0003)
        writeU16(out, 8)
        writeU32(out, total)
        out.write(body)
        return out.toByteArray()
    }
}
