package ru.tsifrokayf.lyudskoe.manager.apk

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Writes an Android APK ZIP archive with proper payload alignment for STORED entries:
 *  - .so native libraries aligned to 16 KB (16384 bytes) for Android 15/16 16 KB page-size support
 *  - all other STORED entries (resources.arsc, .png, .jpg, etc.) aligned to 4 bytes
 *
 * Strips legacy JAR signature entries automatically when copying from an existing APK.
 */
class AlignedApkWriter(outputFile: File) : Closeable {

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            bytesWritten += 1
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            bytesWritten += len
        }
    }

    private val countingOut = CountingOutputStream(BufferedOutputStream(FileOutputStream(outputFile), 64 * 1024))
    private val zos = ZipOutputStream(countingOut).apply {
        setLevel(Deflater.DEFAULT_COMPRESSION)
    }

    fun writeEntry(name: String, data: ByteArray, storeUncompressed: Boolean) {
        val entry = ZipEntry(name)
        entry.time = 0L // deterministic timestamps

        if (storeUncompressed) {
            val crc = CRC32().apply { update(data) }.value
            entry.method = ZipEntry.STORED
            entry.size = data.size.toLong()
            entry.compressedSize = data.size.toLong()
            entry.crc = crc

            // Flush previous bytes so countingOut.bytesWritten is exact
            zos.flush()
            val align = if (name.endsWith(".so")) 16384 else 4
            val nameLen = name.toByteArray(Charsets.UTF_8).size
            val dataOffsetWithoutExtra = countingOut.bytesWritten + 30L + nameLen
            val rem = (dataOffsetWithoutExtra % align).toInt()
            if (rem != 0) {
                val pad = align - rem
                entry.extra = ByteArray(pad)
            }
        } else {
            entry.method = ZipEntry.DEFLATED
        }

        zos.putNextEntry(entry)
        zos.write(data)
        zos.closeEntry()
    }

    override fun close() {
        zos.close()
    }

    companion object {
        fun isSignatureEntry(name: String): Boolean {
            if (!name.startsWith("META-INF/")) return false
            val upper = name.uppercase()
            return upper == "META-INF/MANIFEST.MF" ||
                upper.endsWith(".SF") ||
                upper.endsWith(".RSA") ||
                upper.endsWith(".DSA") ||
                upper.endsWith(".EC")
        }
    }
}
