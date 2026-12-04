package ru.tsifrokayf.lyudskoe.manager.patch

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import ru.tsifrokayf.lyudskoe.manager.model.AddEntry
import ru.tsifrokayf.lyudskoe.manager.model.DeltaEntry
import ru.tsifrokayf.lyudskoe.manager.model.PatchManifest
import ru.tsifrokayf.lyudskoe.manager.model.RemoteReleaseInfo
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipFile

class PatchRepository(private val context: Context) {

    companion object {
        const val GITHUB_REPO = "Tsifrokayf/YandexMusic-Lyudskoe"
        const val RELEASES_API_URL = "https://api.github.com/repos/$GITHUB_REPO/releases/latest"
        const val DONATE_URL = "https://pay.cloudtips.ru/p/d783fec6"
        const val GITHUB_URL = "https://github.com/$GITHUB_REPO"
    }

    private val patchesDir: File
        get() = File(context.filesDir, "patches").apply { mkdirs() }

    suspend fun fetchLatestRelease(): RemoteReleaseInfo = withContext(Dispatchers.IO) {
        val conn = (URL(RELEASES_API_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "LyudskoeManager/1.0")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("GitHub API вернул HTTP $code")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name", "")
            val name = json.optString("name", tag)
            val changelog = json.optString("body", "")
            val assets = json.optJSONArray("assets")
                ?: throw IllegalStateException("В релизе нет прикреплённых файлов патча (.lyud)")

            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val assetName = a.optString("name", "")
                if (assetName.endsWith(".lyud")) {
                    return@withContext RemoteReleaseInfo(
                        tagName = tag,
                        releaseName = name,
                        assetName = assetName,
                        downloadUrl = a.getString("browser_download_url"),
                        assetSizeBytes = a.optLong("size", 0L),
                        changelog = changelog
                    )
                }
            }
            throw IllegalStateException("В релизе $tag не найден файл патча *.lyud")
        } finally {
            conn.disconnect()
        }
    }

    suspend fun downloadPatchBundle(
        release: RemoteReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val target = File(patchesDir, release.assetName)
        if (target.exists() && release.assetSizeBytes > 0L && target.length() == release.assetSizeBytes) {
            onProgress(target.length(), target.length())
            return@withContext target
        }

        val tmp = File(patchesDir, "${release.assetName}.part")
        val conn = (URL(release.downloadUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "LyudskoeManager/1.0")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Не удалось скачать патч: HTTP $code")
            }
            val total = conn.contentLengthLong.takeIf { it > 0L } ?: release.assetSizeBytes
            var downloaded = 0L
            val buf = ByteArray(64 * 1024)
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        onProgress(downloaded, total)
                    }
                }
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target
        } finally {
            conn.disconnect()
        }
    }

    fun readManifest(lyudFile: File): PatchManifest {
        ZipFile(lyudFile).use { zip ->
            val entry = zip.getEntry("manifest.json")
                ?: throw IllegalArgumentException("Некорректный .lyud архив: отсутствует manifest.json")
            val text = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(text)

            val deltasArr = json.getJSONArray("deltas")
            val deltas = List(deltasArr.length()) { i ->
                val d = deltasArr.getJSONObject(i)
                DeltaEntry(
                    entry = d.getString("entry"),
                    delta = d.getString("delta"),
                    origSha256 = d.getString("origSha256"),
                    origSize = d.getInt("origSize"),
                    targetSha256 = d.getString("targetSha256"),
                    targetSize = d.getInt("targetSize"),
                    store = d.optBoolean("store", false)
                )
            }

            val addsArr = json.getJSONArray("adds")
            val adds = List(addsArr.length()) { i ->
                val a = addsArr.getJSONObject(i)
                AddEntry(
                    entry = a.getString("entry"),
                    source = a.getString("source"),
                    sha256 = a.getString("sha256"),
                    size = a.getInt("size"),
                    store = a.optBoolean("store", false)
                )
            }

            return PatchManifest(
                formatVersion = json.optInt("formatVersion", 1),
                name = json.optString("name", "ЛЮДСКОЕ"),
                author = json.optString("author", "Tsifrokayf"),
                targetPackage = json.optString("targetPackage", "ru.yandex.music"),
                targetVersionName = json.getString("targetVersionName"),
                targetVersionCode = json.optLong("targetVersionCode", 0L),
                baseApkSha256 = json.getString("baseApkSha256"),
                zstdWindowLog = json.optInt("zstdWindowLog", 25),
                donateUrl = json.optString("donateUrl", DONATE_URL),
                changelog = json.optString("changelog", ""),
                deltas = deltas,
                adds = adds
            )
        }
    }
}
