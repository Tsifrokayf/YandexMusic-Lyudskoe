package ru.tsifrokayf.lyudskoe.manager.apk

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.tsifrokayf.lyudskoe.manager.crypto.LocalKeystoreManager
import ru.tsifrokayf.lyudskoe.manager.model.InstalledMusicInfo
import ru.tsifrokayf.lyudskoe.manager.model.InstalledStatus
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

class PackageDetector(
    private val context: Context,
    private val keystoreManager: LocalKeystoreManager
) {
    companion object {
        const val TARGET_PACKAGE = "ru.yandex.music"
        const val EXPECTED_BASE_SHA256 = "f02b070b0147794c4ef04be91ab2948c6e6b2d4af0b7f45410c6c1fa974c8758"
    }

    suspend fun inspectInstalled(expectedBaseSha256: String = EXPECTED_BASE_SHA256): InstalledMusicInfo =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val pkgInfo: PackageInfo = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pm.getPackageInfo(TARGET_PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(TARGET_PACKAGE, PackageManager.GET_SIGNATURES)
                }
            } catch (_: PackageManager.NameNotFoundException) {
                return@withContext InstalledMusicInfo(InstalledStatus.NOT_INSTALLED)
            }

            val appInfo = pkgInfo.applicationInfo
            val versionName = pkgInfo.versionName
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            }

            val basePath = appInfo?.sourceDir
            val splits = appInfo?.splitSourceDirs?.toList().orEmpty()
            val certSha = extractSignerSha256(pkgInfo)
            val localCertSha = keystoreManager.getLocalCertSha256OrNull()
            val baseSha = basePath?.let { runCatching { sha256File(File(it)) }.getOrNull() }

            val status = when {
                localCertSha != null && certSha != null && certSha.equals(localCertSha, ignoreCase = true) ->
                    InstalledStatus.PATCHED_BY_MANAGER
                baseSha != null && baseSha.equals(expectedBaseSha256, ignoreCase = true) ->
                    InstalledStatus.OFFICIAL_COMPATIBLE
                versionName?.contains("2026.11.4") == true && baseSha != null ->
                    InstalledStatus.PATCHED_OTHER
                else ->
                    InstalledStatus.OFFICIAL_WRONG_VERSION
            }

            InstalledMusicInfo(
                status = status,
                versionName = versionName,
                versionCode = versionCode,
                baseApkPath = basePath,
                splitApkPaths = splits,
                baseSha256 = baseSha,
                certSha256 = certSha
            )
        }

    private fun extractSignerSha256(pkgInfo: PackageInfo): String? {
        val sigBytes: ByteArray? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val si = pkgInfo.signingInfo
            val arr = if (si?.hasMultipleSigners() == true) si.apkContentsSigners else si?.signingCertificateHistory
            arr?.firstOrNull()?.toByteArray()
        } else {
            @Suppress("DEPRECATION")
            pkgInfo.signatures?.firstOrNull()?.toByteArray()
        }
        return sigBytes?.let { LocalKeystoreManager.sha256Hex(it) }
    }

    fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
