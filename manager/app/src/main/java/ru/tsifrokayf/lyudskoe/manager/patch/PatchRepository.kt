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
        const val VERSION_JSON_URL = "https://raw.githubusercontent.com/$GITHUB_REPO/main/version.json"
        const val DONATE_URL = "https://pay.cloudtips.ru/p/d783fec6"
        const val GITHUB_URL = "https://github.com/$GITHUB_REPO"
        const val BUNDLED_PATCH_REVISION = "2026.11.4-r10"
        const val BUNDLED_LYUD_ASSET = "bundled/lyudskoe-patch-2026.11.4.lyud"

        private const val PREFS_NAME = "lyudskoe_manager_prefs"
        private const val KEY_INSTALLED_PATCH_REV = "installed_patch_revision"
        private const val KEY_CACHED_LYUD_UPDATED_AT = "cached_lyud_updated_at"

        fun compareSemVer(remote: String?, local: String?): Int {
            if (remote.isNullOrBlank() || local.isNullOrBlank()) return 0
            val r = remote.trim().removePrefix("v").split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
            val l = local.trim().removePrefix("v").split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
            val max = maxOf(r.size, l.size)
            for (i in 0 until max) {
                val rv = r.getOrElse(i) { 0 }
                val lv = l.getOrElse(i) { 0 }
                if (rv != lv) return rv.compareTo(lv)
            }
            return 0
        }

        fun comparePatchRevision(remote: String?, local: String?): Int {
            if (remote.isNullOrBlank()) return 0
            if (local.isNullOrBlank()) return 1
            val r = remote.trim()
            val l = local.trim()
            if (r == l) return 0
            val rn = parseRevisionParts(r)
            val ln = parseRevisionParts(l)
            for (i in 0 until maxOf(rn.size, ln.size)) {
                val a = rn.getOrElse(i) { 0 }
                val b = ln.getOrElse(i) { 0 }
                if (a != b) return a.compareTo(b)
            }
            return 0
        }

        private fun parseRevisionParts(s: String): List<Int> {
            val idx = s.indexOf("-r")
            val base = if (idx >= 0) s.substring(0, idx) else s
            val rev = if (idx >= 0) s.substring(idx + 2).filter(Char::isDigit).toIntOrNull() ?: 0 else 0
            val nums = base.split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
            return listOf(
                nums.getOrElse(0) { 0 },
                nums.getOrElse(1) { 0 },
                nums.getOrElse(2) { 0 },
                rev
            )
        }
    }

    private val prefs
        get() = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val patchesDir: File
        get() = File(context.filesDir, "patches").apply { mkdirs() }

    private val updatesDir: File
        get() = File(context.cacheDir, "self_update").apply { mkdirs() }

    fun getInstalledPatchRevision(): String? = prefs.getString(KEY_INSTALLED_PATCH_REV, null)

    fun saveInstalledPatchRevision(revision: String) {
        prefs.edit().putString(KEY_INSTALLED_PATCH_REV, revision).apply()
    }

    fun extractBundledLyud(): File? = runCatching {
        val target = File(patchesDir, "bundled_${BUNDLED_PATCH_REVISION}.lyud")
        val assetLen = runCatching {
            context.assets.openFd(BUNDLED_LYUD_ASSET).use { it.length }
        }.getOrDefault(-1L)
        if (target.exists() && target.length() > 1_000_000L && (assetLen <= 0L || target.length() == assetLen)) {
            return@runCatching target
        }
        val tmp = File(patchesDir, "${target.name}.part")
        context.assets.open(BUNDLED_LYUD_ASSET).use { inp ->
            FileOutputStream(tmp).use { out -> inp.copyTo(out) }
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        target
    }.getOrNull()

    /**
     * Checks latest GitHub Release AND version.json (rate-limit-free fallback/cross-check).
     * Never fails just because a release only contains LyudskoeManager.apk without a .lyud file.
     */
    suspend fun fetchLatestRelease(): RemoteReleaseInfo = withContext(Dispatchers.IO) {
        val fromApi = runCatching { fetchFromGitHubReleasesApi() }.getOrNull()
        val fromJson = runCatching { fetchFromVersionJson() }.getOrNull()

        when {
            fromApi != null && fromJson != null -> {
                // Merge: prefer version.json for clean patchRevision / Manager version / changelog
                val useJsonMgr = fromJson.remoteManagerVersionCode > fromApi.remoteManagerVersionCode ||
                    compareSemVer(fromJson.remoteManagerVersionName, fromApi.remoteManagerVersionName) > 0
                val mergedPatchRev = fromJson.patchRevision.ifBlank { fromApi.patchRevision }
                val mergedUpdatedAt = if (fromApi.assetUpdatedAt.isNotBlank()) fromApi.assetUpdatedAt else mergedPatchRev
                fromApi.copy(
                    releaseName = fromJson.releaseName.ifBlank { fromApi.releaseName },
                    assetName = fromApi.assetName.ifBlank { fromJson.assetName },
                    downloadUrl = fromApi.downloadUrl.ifBlank { fromJson.downloadUrl },
                    assetSizeBytes = if (fromApi.assetSizeBytes > 0L) fromApi.assetSizeBytes else fromJson.assetSizeBytes,
                    assetUpdatedAt = mergedUpdatedAt,
                    patchRevision = mergedPatchRev,
                    changelog = fromJson.changelog.ifBlank { fromApi.changelog },
                    remoteManagerVersionCode = if (useJsonMgr) fromJson.remoteManagerVersionCode else fromApi.remoteManagerVersionCode,
                    remoteManagerVersionName = if (useJsonMgr) fromJson.remoteManagerVersionName else fromApi.remoteManagerVersionName,
                    managerApkName = fromApi.managerApkName ?: fromJson.managerApkName,
                    managerApkUrl = fromApi.managerApkUrl ?: fromJson.managerApkUrl,
                    managerApkSizeBytes = if (fromApi.managerApkSizeBytes > 0L) fromApi.managerApkSizeBytes else fromJson.managerApkSizeBytes
                )
            }
            fromApi != null -> fromApi
            fromJson != null -> fromJson
            else -> fetchFromGitHubReleasesApi() // rethrow concrete error for UI
        }
    }

    private fun fetchFromVersionJson(): RemoteReleaseInfo {
        val conn = (URL("$VERSION_JSON_URL?t=${System.currentTimeMillis()}").openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 15_000
            useCaches = false
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("User-Agent", "LyudskoeManager/2.2")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("version.json HTTP $code")
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            return RemoteReleaseInfo(
                tagName = json.optString("releaseTag", "v2026.11.4"),
                releaseName = json.optString("releaseName", "ЛЮДСКОЕ Manager"),
                assetName = json.optString("lyudAssetName", ""),
                downloadUrl = json.optString("lyudDownloadUrl", ""),
                assetSizeBytes = json.optLong("lyudSizeBytes", 0L),
                assetUpdatedAt = json.optString("patchRevision", ""),
                patchRevision = json.optString("patchRevision", ""),
                changelog = json.optString("changelog", ""),
                managerApkName = json.optString("managerApkName", "LyudskoeManager.apk"),
                managerApkUrl = json.optString("managerApkUrl", "").ifBlank { null },
                managerApkSizeBytes = json.optLong("managerApkSizeBytes", 0L),
                remoteManagerVersionCode = json.optInt("managerVersionCode", 0),
                remoteManagerVersionName = json.optString("managerVersionName", "").ifBlank { null }
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchFromGitHubReleasesApi(): RemoteReleaseInfo {
        val conn = (URL(RELEASES_API_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            useCaches = false
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("User-Agent", "LyudskoeManager/2.2")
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
            val rawBody = json.optString("body", "")
            val meta = parseHiddenMeta(rawBody)
            val cleanChangelog = rawBody.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "").trim()

            val assets = json.optJSONArray("assets")

            var lyudName = ""
            var lyudUrl = ""
            var lyudSize = 0L
            var lyudUpdatedAt = ""

            var mgrName: String? = null
            var mgrUrl: String? = null
            var mgrSize = 0L

            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val assetName = a.optString("name", "")
                    when {
                        assetName.endsWith(".lyud") -> {
                            lyudName = assetName
                            lyudUrl = a.getString("browser_download_url")
                            lyudSize = a.optLong("size", 0L)
                            lyudUpdatedAt = a.optString("updated_at", "")
                        }
                        assetName.endsWith(".apk") && assetName.contains("Manager", ignoreCase = true) -> {
                            mgrName = assetName
                            mgrUrl = a.getString("browser_download_url")
                            mgrSize = a.optLong("size", 0L)
                        }
                    }
                }
            }

            val patchRev = meta["patch-revision"]
                ?: "${tag}_${lyudSize}_${lyudUpdatedAt}"
            val remoteMgrCode = meta["manager-version-code"]?.toIntOrNull() ?: 0
            // Also extract "Manager v2.2.0" from title if hidden comment was edited/removed on GitHub web
            val titleVer = Regex("Manager\\s+v?(\\d+\\.\\d+(?:\\.\\d+)?)", RegexOption.IGNORE_CASE)
                .find(name)?.groupValues?.getOrNull(1)
            val remoteMgrName = meta["manager-version-name"] ?: titleVer

            return RemoteReleaseInfo(
                tagName = tag,
                releaseName = name,
                assetName = lyudName,
                downloadUrl = lyudUrl,
                assetSizeBytes = lyudSize,
                assetUpdatedAt = lyudUpdatedAt,
                patchRevision = patchRev,
                changelog = cleanChangelog,
                managerApkName = mgrName,
                managerApkUrl = mgrUrl,
                managerApkSizeBytes = mgrSize,
                remoteManagerVersionCode = remoteMgrCode,
                remoteManagerVersionName = remoteMgrName
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun parseHiddenMeta(body: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val commentMatch = Regex("<!--\\s*(.*?)\\s*-->", RegexOption.DOT_MATCHES_ALL).findAll(body)
        for (m in commentMatch) {
            val content = m.groupValues[1]
            for (part in content.split(';', '\n')) {
                val idx = part.indexOf(':')
                if (idx > 0) {
                    val k = part.substring(0, idx).trim().lowercase()
                    val v = part.substring(idx + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) {
                        result[k] = v
                    }
                }
            }
        }
        return result
    }

    suspend fun downloadPatchBundle(
        release: RemoteReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File = withContext(Dispatchers.IO) {
        require(release.downloadUrl.isNotBlank() && release.assetName.isNotBlank()) {
            "В релизе ${release.tagName} не найден файл патча .lyud"
        }
        val target = File(patchesDir, release.assetName)
        val cachedUpdatedAt = prefs.getString(KEY_CACHED_LYUD_UPDATED_AT, "") ?: ""
        val upToDate = target.exists() &&
            release.assetSizeBytes > 0L &&
            target.length() == release.assetSizeBytes &&
            (release.assetUpdatedAt.isEmpty() || cachedUpdatedAt == release.assetUpdatedAt)

        if (upToDate) {
            onProgress(target.length(), target.length())
            return@withContext target
        }

        val downloaded = downloadFile(
            url = release.downloadUrl,
            target = target,
            expectedSize = release.assetSizeBytes,
            onProgress = onProgress
        )
        prefs.edit().putString(KEY_CACHED_LYUD_UPDATED_AT, release.assetUpdatedAt).apply()
        downloaded
    }

    suspend fun downloadManagerApk(
        release: RemoteReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val url = release.managerApkUrl
            ?: throw IllegalStateException("В релизе не найден APK-файл менеджера")
        val name = release.managerApkName ?: "LyudskoeManager.apk"
        val target = File(updatesDir, name)
        downloadFile(url, target, release.managerApkSizeBytes, onProgress)
    }

    private fun downloadFile(
        url: String,
        target: File,
        expectedSize: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File {
        val tmp = File(target.parentFile, "${target.name}.part")
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "LyudskoeManager/2.2")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Не удалось скачать файл: HTTP $code")
            }
            val total = conn.contentLengthLong.takeIf { it > 0L } ?: expectedSize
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
            return target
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
