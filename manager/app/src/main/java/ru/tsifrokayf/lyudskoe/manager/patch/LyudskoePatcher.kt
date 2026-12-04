package ru.tsifrokayf.lyudskoe.manager.patch

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.DisplayMetrics
import com.android.apksig.ApkSigner
import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdDecompressCtx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.tsifrokayf.lyudskoe.manager.apk.AlignedApkWriter
import ru.tsifrokayf.lyudskoe.manager.apk.PackageDetector
import ru.tsifrokayf.lyudskoe.manager.crypto.LocalKeystoreManager
import ru.tsifrokayf.lyudskoe.manager.model.InstalledMusicInfo
import ru.tsifrokayf.lyudskoe.manager.model.InstalledStatus
import ru.tsifrokayf.lyudskoe.manager.model.PatchManifest
import ru.tsifrokayf.lyudskoe.manager.model.PreparedInstallSet
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Revenge Manager-inspired on-device patcher for Yandex Music -> ЛЮДСКОЕ.
 *
 * Patches ONLY the user's own official base.apk using zstd binary deltas (.lyud),
 * preserves 16 KB page alignment, signs locally with an on-device keystore via apksig v2/v3,
 * and re-signs split APKs (ABI, density, language) so Android installs them in a single session.
 */
class LyudskoePatcher(
    private val context: Context,
    private val keystoreManager: LocalKeystoreManager,
    private val detector: PackageDetector,
    private val repository: PatchRepository
) {
    sealed class SourceInput {
        data class InstalledApp(val info: InstalledMusicInfo) : SourceInput()
        data class UserSelectedFile(val uri: Uri, val displayName: String) : SourceInput()
        data object CachedOfficialBackup : SourceInput()
    }

    data class ExtractedSource(
        val baseApk: File,
        val splitApks: List<File>
    )

    private val workDir: File
        get() = File(context.cacheDir, "patch_work").apply { mkdirs() }

    private val outputDir: File
        get() = File(context.filesDir, "signed_output").apply { mkdirs() }

    private val officialCacheDir: File
        get() = File(context.filesDir, "official_cache")

    fun hasCachedOfficialBackup(): Boolean {
        val base = File(officialCacheDir, "base.apk")
        return base.exists() && base.length() > 1_000_000L
    }

    fun clearCachedOfficialBackup() {
        officialCacheDir.deleteRecursively()
    }

    private fun saveOfficialBackup(extracted: ExtractedSource) {
        runCatching {
            officialCacheDir.deleteRecursively()
            officialCacheDir.mkdirs()
            extracted.baseApk.copyTo(File(officialCacheDir, "base.apk"), overwrite = true)
            for (split in extracted.splitApks) {
                split.copyTo(File(officialCacheDir, split.name), overwrite = true)
            }
        }
    }

    suspend fun runPatchPipeline(
        source: SourceInput,
        lyudFile: File,
        installedInfo: InstalledMusicInfo,
        onStepUpdate: (stepId: String, running: Boolean, done: Boolean, error: Boolean, detail: String) -> Unit
    ): PreparedInstallSet = withContext(Dispatchers.IO) {
        workDir.deleteRecursively()
        workDir.mkdirs()
        outputDir.deleteRecursively()
        outputDir.mkdirs()

        // 1. Parse .lyud manifest
        onStepUpdate("manifest", true, false, false, "Чтение manifest.json...")
        val manifest = repository.readManifest(lyudFile)
        onStepUpdate(
            "manifest",
            false,
            true,
            false,
            "Патч ${manifest.name} для ${manifest.targetVersionName} (${manifest.deltas.size} дельт, ${manifest.adds.size} файлов)"
        )

        // 2. Extract official base.apk + splits (copies BEFORE any uninstall!)
        onStepUpdate("extract", true, false, false, "Копирование официального base.apk и сплитов...")
        val extracted = extractSource(source)
        onStepUpdate(
            "extract",
            false,
            true,
            false,
            "base.apk (${formatMb(extracted.baseApk.length())}) + ${extracted.splitApks.size} сплитов"
        )

        // 3. Verify official base.apk SHA-256
        onStepUpdate("verify", true, false, false, "Проверка SHA-256 официального base.apk...")
        val actualSha = detector.sha256File(extracted.baseApk)
        if (!actualSha.equals(manifest.baseApkSha256, ignoreCase = true)) {
            val shortActual = actualSha.take(12)
            val shortExpected = manifest.baseApkSha256.take(12)
            throw IllegalStateException(
                "Несовместимая версия Яндекс Музыки!\n" +
                    "Требуется официальная ${manifest.targetVersionName} (SHA-256: $shortExpected…), " +
                    "а получено: $shortActual….\n" +
                    "Установите официальную Яндекс Музыку ${manifest.targetVersionName} или выберите её .apks вручную."
            )
        }
        onStepUpdate("verify", false, true, false, "SHA-256 совпадает (${actualSha.take(12)}…)")

        // Save verified official base + splits locally for seamless 1-tap future patch updates
        if (source !is SourceInput.CachedOfficialBackup) {
            saveOfficialBackup(extracted)
        }

        // 4. Apply zstd binary deltas + write 16 KB aligned patched_base_unsigned.apk
        onStepUpdate("patch", true, false, false, "Применение бинарных патчей (zstd)...")
        val unsignedBase = File(workDir, "patched_base_unsigned.apk")
        applyBinaryPatch(extracted.baseApk, lyudFile, manifest, unsignedBase) { idx, total, name ->
            onStepUpdate("patch", true, false, false, "Патч $idx/$total: $name")
        }
        onStepUpdate(
            "patch",
            false,
            true,
            false,
            "Собран base.apk (${formatMb(unsignedBase.length())}, 16KB align)"
        )

        // 5. Sign patched base.apk + re-sign all split APKs with persistent local keystore
        onStepUpdate("sign", true, false, false, "Локальная подпись APK (v2 + v3)...")
        val identity = keystoreManager.getOrCreateIdentity()
        val signedApks = mutableListOf<File>()

        val signedBase = File(outputDir, "base.apk")
        signApk(unsignedBase, signedBase, identity)
        signedApks.add(signedBase)

        for ((idx, splitFile) in extracted.splitApks.withIndex()) {
            onStepUpdate("sign", true, false, false, "Подпись сплита ${idx + 1}/${extracted.splitApks.size}: ${splitFile.name}")
            val cleanedSplit = File(workDir, "clean_${splitFile.name}")
            repackAndAlignSplit(splitFile, cleanedSplit)
            val signedSplit = File(outputDir, splitFile.name)
            signApk(cleanedSplit, signedSplit, identity)
            signedApks.add(signedSplit)
        }
        onStepUpdate(
            "sign",
            false,
            true,
            false,
            "Подписано файлов: ${signedApks.size} (ключ ${identity.certSha256.take(10)}…)"
        )

        // Needs uninstall first if ru.yandex.music is currently installed with a DIFFERENT signature
        val needsUninstall = installedInfo.status == InstalledStatus.OFFICIAL_COMPATIBLE ||
            installedInfo.status == InstalledStatus.OFFICIAL_WRONG_VERSION ||
            installedInfo.status == InstalledStatus.PATCHED_OTHER

        PreparedInstallSet(
            signedApks = signedApks,
            needsUninstallFirst = needsUninstall
        )
    }

    private fun extractSource(source: SourceInput): ExtractedSource {
        val srcDir = File(workDir, "src").apply { mkdirs() }
        return when (source) {
            is SourceInput.CachedOfficialBackup -> {
                val cachedBase = File(officialCacheDir, "base.apk")
                if (!cachedBase.exists()) {
                    throw IllegalStateException("Локальный кэш официального APK не найден — выберите .apks вручную")
                }
                val baseCopy = File(srcDir, "base.apk")
                cachedBase.copyTo(baseCopy, overwrite = true)
                val splits = officialCacheDir.listFiles()
                    .orEmpty()
                    .filter { it.isFile && it.name.endsWith(".apk") && it.name != "base.apk" }
                    .map { f ->
                        val dst = File(srcDir, f.name)
                        f.copyTo(dst, overwrite = true)
                        dst
                    }
                ExtractedSource(baseCopy, splits)
            }
            is SourceInput.InstalledApp -> {
                val baseSrc = source.info.baseApkPath?.let { File(it) }
                    ?: throw IllegalStateException("Путь к установленной Яндекс Музыке не найден")
                val baseCopy = File(srcDir, "base.apk")
                baseSrc.copyTo(baseCopy, overwrite = true)

                val splits = source.info.splitApkPaths.mapIndexed { idx, path ->
                    val f = File(path)
                    val dst = File(srcDir, f.name.ifBlank { "split_$idx.apk" })
                    f.copyTo(dst, overwrite = true)
                    dst
                }
                ExtractedSource(baseCopy, splits)
            }
            is SourceInput.UserSelectedFile -> {
                val picked = File(srcDir, "picked_input")
                context.contentResolver.openInputStream(source.uri)?.use { input ->
                    FileOutputStream(picked).use { out -> input.copyTo(out) }
                } ?: throw IllegalStateException("Не удалось прочитать выбранный файл")

                // Check if picked file is an .apks/.xapk/.zip containing base.apk or a direct .apk
                ZipFile(picked).use { zf ->
                    val hasNestedBase = zf.getEntry("base.apk") != null ||
                        zf.entries().asSequence().any { it.name.endsWith("/base.apk") || it.name == "ru.yandex.music.apk" }
                    if (hasNestedBase) {
                        extractFromApksBundle(zf, srcDir)
                    } else if (zf.getEntry("AndroidManifest.xml") != null && zf.getEntry("classes.dex") != null) {
                        val baseFile = File(srcDir, "base.apk")
                        picked.copyTo(baseFile, overwrite = true)
                        ExtractedSource(baseFile, emptyList())
                    } else {
                        throw IllegalArgumentException(
                            "Выбранный файл не является APK или .apks-архивом Яндекс Музыки"
                        )
                    }
                }
            }
        }
    }

    private fun extractFromApksBundle(zf: ZipFile, dstDir: File): ExtractedSource {
        var baseFile: File? = null
        val allSplitEntries = mutableListOf<ZipEntry>()

        val entries = zf.entries()
        while (entries.hasMoreElements()) {
            val e = entries.nextElement()
            if (e.isDirectory || !e.name.endsWith(".apk")) continue
            val simpleName = e.name.substringAfterLast('/')
            if (simpleName == "base.apk" || simpleName == "ru.yandex.music.apk") {
                val out = File(dstDir, "base.apk")
                zf.getInputStream(e).use { inp -> FileOutputStream(out).use { inp.copyTo(it) } }
                baseFile = out
            } else {
                allSplitEntries.add(e)
            }
        }

        val resolvedBase = baseFile
            ?: throw IllegalStateException("Внутри .apks-архива не найден base.apk")

        val selectedSplits = selectCompatibleSplits(allSplitEntries).map { e ->
            val name = e.name.substringAfterLast('/')
            val out = File(dstDir, name)
            zf.getInputStream(e).use { inp -> FileOutputStream(out).use { inp.copyTo(it) } }
            out
        }
        return ExtractedSource(resolvedBase, selectedSplits)
    }

    private fun selectCompatibleSplits(entries: List<ZipEntry>): List<ZipEntry> {
        if (entries.isEmpty()) return emptyList()

        val primaryAbis = Build.SUPPORTED_ABIS.map { it.replace('-', '_') }
        val dpiBucket = when (context.resources.displayMetrics.densityDpi) {
            in 0..DisplayMetrics.DENSITY_LOW -> "ldpi"
            in (DisplayMetrics.DENSITY_LOW + 1)..DisplayMetrics.DENSITY_MEDIUM -> "mdpi"
            in (DisplayMetrics.DENSITY_MEDIUM + 1)..DisplayMetrics.DENSITY_HIGH -> "hdpi"
            in (DisplayMetrics.DENSITY_HIGH + 1)..DisplayMetrics.DENSITY_XHIGH -> "xhdpi"
            in (DisplayMetrics.DENSITY_XHIGH + 1)..DisplayMetrics.DENSITY_XXHIGH -> "xxhdpi"
            else -> "xxxhdpi"
        }

        val knownAbis = setOf("arm64_v8a", "armeabi_v7a", "x86", "x86_64")
        val knownDpis = setOf("ldpi", "mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi", "tvdpi")

        val abiEntries = mutableMapOf<String, ZipEntry>()
        val dpiEntries = mutableMapOf<String, ZipEntry>()
        val otherEntries = mutableListOf<ZipEntry>()

        for (e in entries) {
            val name = e.name.substringAfterLast('/').removeSuffix(".apk")
            val token = name.substringAfterLast('.')
            when {
                token in knownAbis -> abiEntries[token] = e
                token in knownDpis -> dpiEntries[token] = e
                else -> otherEntries.add(e) // languages (ru, en) or feature splits
            }
        }

        val chosen = mutableListOf<ZipEntry>()
        // Pick best matching ABI
        val bestAbi = primaryAbis.firstOrNull { it in abiEntries }?.let { abiEntries[it] }
            ?: abiEntries.values.firstOrNull()
        if (bestAbi != null) chosen.add(bestAbi)

        // Pick best matching DPI (prefer exact bucket, else highest available)
        val bestDpi = dpiEntries[dpiBucket]
            ?: dpiEntries["xxhdpi"]
            ?: dpiEntries["xxxhdpi"]
            ?: dpiEntries["xhdpi"]
            ?: dpiEntries.values.firstOrNull()
        if (bestDpi != null) chosen.add(bestDpi)

        // Include language/feature splits (e.g. config.ru.apk, config.en.apk)
        chosen.addAll(otherEntries)
        return chosen
    }

    private fun applyBinaryPatch(
        officialBase: File,
        lyudFile: File,
        manifest: PatchManifest,
        outUnsignedBase: File,
        onEntryProgress: (idx: Int, total: Int, entryName: String) -> Unit
    ) {
        val deltaNames = manifest.deltas.map { it.entry }.toSet()
        val addNames = manifest.adds.map { it.entry }.toSet()
        val skipOriginal = deltaNames + addNames

        ZipFile(officialBase).use { baseZip ->
            ZipFile(lyudFile).use { patchZip ->
                AlignedApkWriter(outUnsignedBase).use { writer ->
                    // 1. Copy all untouched entries from official base.apk
                    val origEntries = baseZip.entries()
                    while (origEntries.hasMoreElements()) {
                        val e = origEntries.nextElement()
                        if (e.isDirectory) continue
                        if (AlignedApkWriter.isSignatureEntry(e.name)) continue
                        if (e.name in skipOriginal) continue

                        val bytes = baseZip.getInputStream(e).use { it.readBytes() }
                        val store = e.method == ZipEntry.STORED
                        writer.writeEntry(e.name, bytes, store)
                    }

                    // 2. Apply zstd --patch-from binary deltas
                    val totalDeltas = manifest.deltas.size
                    for ((idx, d) in manifest.deltas.withIndex()) {
                        onEntryProgress(idx + 1, totalDeltas, d.entry)

                        val origEntry = baseZip.getEntry(d.entry)
                            ?: throw IllegalStateException("В base.apk не найден файл ${d.entry}")
                        val origBytes = baseZip.getInputStream(origEntry).use { it.readBytes() }
                        val origSha = LocalKeystoreManager.sha256Hex(origBytes)
                        if (!origSha.equals(d.origSha256, ignoreCase = true)) {
                            throw IllegalStateException("Не совпала контрольная сумма исходного ${d.entry}")
                        }

                        val deltaEntry = patchZip.getEntry(d.delta)
                            ?: throw IllegalStateException("В .lyud не найдена дельта ${d.delta}")
                        val deltaBytes = patchZip.getInputStream(deltaEntry).use { it.readBytes() }

                        val patchedBytes = ByteArray(d.targetSize)
                        ZstdDecompressCtx().use { ctx ->
                            ctx.loadDict(origBytes)
                            val decompressed = ctx.decompressByteArray(
                                patchedBytes,
                                0,
                                patchedBytes.size,
                                deltaBytes,
                                0,
                                deltaBytes.size
                            )
                            if (Zstd.isError(decompressed.toLong()) || decompressed != d.targetSize) {
                                throw IllegalStateException(
                                    "Ошибка zstd при патче ${d.entry}: code=$decompressed (ожидалось ${d.targetSize})"
                                )
                            }
                        }

                        val targetSha = LocalKeystoreManager.sha256Hex(patchedBytes)
                        if (!targetSha.equals(d.targetSha256, ignoreCase = true)) {
                            throw IllegalStateException("Повреждён результат патча ${d.entry}")
                        }
                        writer.writeEntry(d.entry, patchedBytes, d.store)
                    }

                    // 3. Add original ЛЮДСКОЕ assets & icons
                    for (a in manifest.adds) {
                        val srcEntry = patchZip.getEntry(a.source)
                            ?: throw IllegalStateException("В .lyud не найден ресурс ${a.source}")
                        val blob = patchZip.getInputStream(srcEntry).use { it.readBytes() }
                        val actualSha = LocalKeystoreManager.sha256Hex(blob)
                        if (!actualSha.equals(a.sha256, ignoreCase = true)) {
                            throw IllegalStateException("Повреждён ресурс ${a.entry} в .lyud")
                        }
                        writer.writeEntry(a.entry, blob, a.store)
                    }
                }
            }
        }
    }

    private fun repackAndAlignSplit(inputSplit: File, outputSplit: File) {
        ZipFile(inputSplit).use { zf ->
            AlignedApkWriter(outputSplit).use { writer ->
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory || AlignedApkWriter.isSignatureEntry(e.name)) continue
                    val bytes = zf.getInputStream(e).use { it.readBytes() }
                    writer.writeEntry(e.name, bytes, e.method == ZipEntry.STORED)
                }
            }
        }
    }

    private fun signApk(inputApk: File, outputApk: File, identity: LocalKeystoreManager.SigningIdentity) {
        val signerConfig = ApkSigner.SignerConfig.Builder(
            "lyudskoe",
            identity.privateKey,
            listOf(identity.certificate)
        ).build()

        ApkSigner.Builder(listOf(signerConfig))
            .setInputApk(inputApk)
            .setOutputApk(outputApk)
            .setMinSdkVersion(26)
            .setV1SigningEnabled(false)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .build()
            .sign()
    }

    private fun formatMb(bytes: Long): String = String.format("%.1f МБ", bytes / (1024.0 * 1024.0))
}
