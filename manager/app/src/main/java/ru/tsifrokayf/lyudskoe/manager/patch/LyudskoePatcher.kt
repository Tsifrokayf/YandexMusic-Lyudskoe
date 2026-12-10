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
        data class AlreadyPatchedInPlace(val info: InstalledMusicInfo) : SourceInput()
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
        lyudFile: File?,
        installedInfo: InstalledMusicInfo,
        safeModeOnly: Boolean = false,
        onStepUpdate: (stepId: String, running: Boolean, done: Boolean, error: Boolean, detail: String) -> Unit
    ): PreparedInstallSet = withContext(Dispatchers.IO) {
        workDir.deleteRecursively()
        workDir.mkdirs()
        outputDir.deleteRecursively()
        outputDir.mkdirs()

        // 1. Parse .lyud manifest if available
        onStepUpdate("manifest", true, false, false, "Проверка режима патчинга...")
        val manifest: PatchManifest? = lyudFile?.let { runCatching { repository.readManifest(it) }.getOrNull() }
        onStepUpdate(
            "manifest",
            false,
            true,
            false,
            if (manifest != null) {
                "Точный .lyud (${manifest.targetVersionName}) + универсальный движок для любых версий"
            } else {
                "Универсальный автономный режим (любая версия Яндекс Музыки)"
            }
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

        // 3. Check SHA-256 -> choose Exact Delta (.lyud), In-Place Refresh, OR Universal Bytecode Patcher
        onStepUpdate("verify", true, false, false, "Определение версии base.apk (SHA-256)...")
        val actualSha = detector.sha256File(extracted.baseApk)
        val extractedIsAlreadyPatched = detector.isLyudskoeApk(extracted.baseApk)
        val isInPlaceRefresh = source is SourceInput.AlreadyPatchedInPlace || extractedIsAlreadyPatched
        val useExactDelta = !isInPlaceRefresh && manifest != null && lyudFile != null &&
            actualSha.equals(manifest.baseApkSha256, ignoreCase = true)

        when {
            isInPlaceRefresh ->
                onStepUpdate("verify", false, true, false, "Обновление поверх ЛЮДСКОЕ (рантайм + база + иконка, без удаления)")
            useExactDelta ->
                onStepUpdate("verify", false, true, false, "Точное совпадение ${manifest!!.targetVersionName} — быстрый дельта-патч (.lyud)")
            else ->
                onStepUpdate("verify", false, true, false, "Другая версия (${actualSha.take(10)}…) — включён универсальный патчер (dexlib2)")
        }

        // Save official base + splits locally for seamless 1-tap future patch updates (never pollute with patched APK!)
        if (!extractedIsAlreadyPatched && source !is SourceInput.CachedOfficialBackup && source !is SourceInput.AlreadyPatchedInPlace) {
            saveOfficialBackup(extracted)
        }

        val uniAssetsForSplits = loadUniversalAssets(lyudFile)
        val hasAbiSplit = extracted.splitApks.any { detectSplitAbi(it) != null }

        // 4. Patch base.apk (Exact Delta, In-Place Refresh, OR Universal Bytecode Patcher)
        val unsignedBase = File(workDir, "patched_base_unsigned.apk")
        when {
            isInPlaceRefresh -> {
                onStepUpdate("patch", true, false, false, "Обновление поверх ЛЮДСКОЕ (Rust + Liquid Glass + Pro EQ 1-в-1)...")
                val summary = refreshAlreadyPatchedBaseApk(
                    installedBase = extracted.baseApk,
                    outUnsignedBase = unsignedBase,
                    assets = uniAssetsForSplits,
                    skipNativeLibsInBase = hasAbiSplit
                ) { msg ->
                    onStepUpdate("patch", true, false, false, msg)
                }
                onStepUpdate("patch", false, true, false, summary)
            }
            useExactDelta -> {
                onStepUpdate("patch", true, false, false, "Применение бинарных патчей (zstd)...")
                applyBinaryPatch(extracted.baseApk, lyudFile!!, manifest!!, unsignedBase, skipNativeLibsInBase = hasAbiSplit) { idx, total, name ->
                    onStepUpdate("patch", true, false, false, "Патч $idx/$total: $name")
                }
                onStepUpdate(
                    "patch",
                    false,
                    true,
                    false,
                    "Точный патч собран (${formatMb(unsignedBase.length())}, 16 КБ)"
                )
            }
            else -> {
                onStepUpdate("patch", true, false, false, if (safeModeOnly) "Запуск универсального патчера (совместимый режим)..." else "Запуск универсального патчера байткода...")
                val report = UniversalYandexPatcher.patchAnyBaseApk(
                    inputBaseApk = extracted.baseApk,
                    outputUnsignedApk = unsignedBase,
                    assets = uniAssetsForSplits,
                    safeModeOnly = safeModeOnly
                ) { msg ->
                    onStepUpdate("patch", true, false, false, msg)
                }
                val hooksSummary = report.matchedHooks.joinToString(", ") { it.substringBefore(" (") }
                onStepUpdate(
                    "patch",
                    false,
                    true,
                    false,
                    "Хуки (${report.matchedHooks.size}): $hooksSummary"
                )
            }
        }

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
            repackAndAlignSplit(splitFile, cleanedSplit, uniAssetsForSplits.nativeLibsToBundle)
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
            installedInfo.status == InstalledStatus.OFFICIAL_ANY_VERSION ||
            installedInfo.status == InstalledStatus.PATCHED_OTHER

        PreparedInstallSet(
            signedApks = signedApks,
            needsUninstallFirst = needsUninstall
        )
    }

    private fun loadUniversalAssets(lyudFile: File?): UniversalYandexPatcher.UniversalAssets {
        val am = context.assets
        val runtimeDex = am.open("universal/lyudskoe_runtime.dex").use { it.readBytes() }
        val launcherFgPng = am.open("universal/icons/ic_launcher_foreground.png").use { it.readBytes() }

        val densities = listOf("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")
        val mipmaps = LinkedHashMap<String, ByteArray>()
        for (d in densities) {
            mipmaps[d] = am.open("universal/icons/ic_launcher_$d.webp").use { it.readBytes() }
            mipmaps["${d}_round"] = am.open("universal/icons/ic_launcher_round_$d.webp").use { it.readBytes() }
        }

        val bundleNames = listOf(
            "uncensored_db.tsv",
            "uncensored_tracks.tsv",
            "uncensored_removed.txt",
            "cover_lyudskoe.jpg",
            "cover_shaurma.jpg",
            "lyudskoe_patch_rev.txt"
        )
        val assetsMap = LinkedHashMap<String, ByteArray>()
        for (name in bundleNames) {
            runCatching {
                assetsMap[name] = am.open("universal/$name").use { it.readBytes() }
            }
        }

        val nativeLibs = LinkedHashMap<String, ByteArray>()
        for (abi in listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")) {
            val relPath = "lib/$abi/liblyudskoe_hires.so"
            runCatching {
                nativeLibs[relPath] = am.open("universal/$relPath").use { it.readBytes() }
            }
        }

        // If a newer .lyud bundle was downloaded, prefer its fresher track database & native Hi-Res libs!
        if (lyudFile != null && lyudFile.exists()) {
            runCatching {
                ZipFile(lyudFile).use { zf ->
                    for (name in bundleNames) {
                        val e = zf.getEntry("add/assets/$name")
                        if (e != null) {
                            assetsMap[name] = zf.getInputStream(e).use { it.readBytes() }
                        }
                    }
                    for (abi in listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")) {
                        val relPath = "lib/$abi/liblyudskoe_hires.so"
                        val e = zf.getEntry("add/$relPath")
                        if (e != null) {
                            nativeLibs[relPath] = zf.getInputStream(e).use { it.readBytes() }
                        }
                    }
                }
            }
        }

        return UniversalYandexPatcher.UniversalAssets(
            runtimeDex = runtimeDex,
            assetsToBundle = assetsMap,
            launcherFgPng = launcherFgPng,
            mipmapWebps = mipmaps,
            nativeLibsToBundle = nativeLibs
        )
    }

    /**
     * In-place refresher for an already-patched ru.yandex.music APK (e.g. patched with Manager v1.0.0
     * before official_cache existed): updates launcher icons (arsc + png + mipmaps + adaptive XML),
     * refreshes bundled track catalog/covers, refreshes native Hi-Res libs, and updates runtime DEX
     * if present, without duplicating existing bytecode hooks or requiring reinstall.
     */
    private fun isOwnedRuntimeClass(type: String): Boolean {
        return type.startsWith("Lru/yandex/music/uncensored/") ||
            type.startsWith("LUnCensoredHook") ||
            type.startsWith("LUnCensoredCoverPath") ||
            type.startsWith("LLyudskoeHiResProcessor") ||
            type.startsWith("LLyudskoeFmp4SeekHelper")
    }

    private fun refreshAlreadyPatchedBaseApk(
        installedBase: File,
        outUnsignedBase: File,
        assets: UniversalYandexPatcher.UniversalAssets,
        skipNativeLibsInBase: Boolean = false,
        onProgress: (String) -> Unit = {}
    ): String {
        val opcodes = com.android.tools.smali.dexlib2.Opcodes.forApi(30)
        var iconsUpdated = 0
        var runtimeUpdated = false
        var overlayClassesApplied = 0

        ZipFile(installedBase).use { zf ->
            val origArsc = zf.getInputStream(zf.getEntry("resources.arsc")).use { it.readBytes() }
            val (patchedArsc, replacedFgPaths) = BinaryXmlResourcePatcher.patchResourcesArsc(origArsc)

            val fgTargets = LinkedHashSet<String>(replacedFgPaths)
            val entriesSeq = zf.entries().asSequence().map { it.name }.toList()
            for (name in entriesSeq) {
                if (name.startsWith("res/") && name.endsWith("/ic_launcher_foreground.png")) {
                    fgTargets.add(name)
                }
            }

            val dexNames = entriesSeq
                .filter { it.matches(Regex("classes\\d*\\.dex")) }
                .sortedWith(compareBy<String> { if (it == "classes.dex") 1 else it.removePrefix("classes").removeSuffix(".dex").toIntOrNull() ?: 999 })
                .toList()
            val hasUniversalProps = zf.getEntry("assets/lyudskoe_universal.properties") != null

            // Check if full 1-to-1 2026.11.4 class overlay is available for exact in-place upgrade (r1..r7 -> r8)
            val overlayBytes = if (!hasUniversalProps && "classes7.dex" in dexNames) {
                runCatching { context.assets.open("universal/overlay_2026_11_4.dex").use { it.readBytes() } }.getOrNull()
            } else null
            val overlayJsonText = if (overlayBytes != null) {
                runCatching { context.assets.open("universal/overlay_2026_11_4.json").bufferedReader(Charsets.UTF_8).use { it.readText() } }.getOrNull()
            } else null

            val overlayByDex = LinkedHashMap<String, MutableList<com.android.tools.smali.dexlib2.iface.ClassDef>>()
            val allOverlayTypes = HashSet<String>()
            val removeFromDex = HashMap<String, MutableSet<String>>()

            if (overlayBytes != null && overlayJsonText != null) {
                val json = org.json.JSONObject(overlayJsonText)
                val targetDexObj = json.getJSONObject("targetDex")
                val targetDexMap = HashMap<String, String>()
                val keys = targetDexObj.keys()
                while (keys.hasNext()) {
                    val clsType = keys.next()
                    val dn = targetDexObj.getString(clsType)
                    targetDexMap[clsType] = dn
                    allOverlayTypes.add(clsType)
                }
                val remObj = json.optJSONObject("removeFromDex")
                if (remObj != null) {
                    val rKeys = remObj.keys()
                    while (rKeys.hasNext()) {
                        val dn = rKeys.next()
                        val arr = remObj.getJSONArray(dn)
                        val set = removeFromDex.getOrPut(dn) { HashSet() }
                        for (i in 0 until arr.length()) set.add(arr.getString(i))
                    }
                }
                val overlayDex = com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile(opcodes, overlayBytes)
                for (cls in overlayDex.classes) {
                    val dn = targetDexMap[cls.type] ?: "classes7.dex"
                    overlayByDex.getOrPut(dn) { ArrayList() }.add(cls)
                    allOverlayTypes.add(cls.type)
                }
            }

            val useFullOverlay = overlayByDex.isNotEmpty()
            val dexesToRewrite: Set<String> = if (useFullOverlay) {
                dexNames.filter { dn ->
                    dn == "classes7.dex" || overlayByDex.containsKey(dn) || removeFromDex.containsKey(dn)
                }.toSet()
            } else {
                emptySet()
            }

            // Fallback runtime-only target DEX when overlay is not applicable (e.g. Universal other version)
            var targetRuntimeDexName: String? = null
            var targetRuntimeDexFile: com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile? = null
            if (!useFullOverlay) {
                for (dexName in dexNames.asReversed()) {
                    val entry = zf.getEntry(dexName) ?: continue
                    val dexBytes = zf.getInputStream(entry).use { it.readBytes() }
                    val parsed = runCatching {
                        com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile(opcodes, dexBytes)
                    }.getOrNull() ?: continue
                    if (parsed.classes.any { it.type == "Lru/yandex/music/uncensored/UnCensoredManager;" }) {
                        targetRuntimeDexName = dexName
                        targetRuntimeDexFile = parsed
                        break
                    }
                }
            }

            val skipNames = HashSet<String>().apply {
                add("resources.arsc")
                addAll(fgTargets)
                for (fg in replacedFgPaths) add(fg.removeSuffix(".png") + ".xml")
                for (k in assets.assetsToBundle.keys) add("assets/$k")
                for (libPath in assets.nativeLibsToBundle.keys) add(libPath)
                if (useFullOverlay) {
                    addAll(dexesToRewrite)
                } else if (targetRuntimeDexName != null) {
                    add(targetRuntimeDexName!!)
                }
            }
            val existingBaseAbis = entriesSeq
                .filter { it.startsWith("lib/") && it.count { c -> c == '/' } >= 2 }
                .map { it.substringAfter("lib/").substringBefore("/") }
                .toSet()

            AlignedApkWriter(outUnsignedBase).use { writer ->
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory || AlignedApkWriter.isSignatureEntry(e.name)) continue
                    if (e.name in skipNames) continue

                    // Replace launcher mipmaps
                    val mipmapKey = matchMipmapKey(e.name)
                    if (mipmapKey != null && mipmapKey in assets.mipmapWebps) {
                        writer.writeEntry(e.name, assets.mipmapWebps[mipmapKey]!!, storeUncompressed = true)
                        iconsUpdated++
                        continue
                    }

                    // Strip <monochrome> from adaptive icon XMLs
                    if (e.name.startsWith("res/mipmap-anydpi") && e.name.endsWith(".xml") && e.name.contains("ic_launcher")) {
                        val origXml = zf.getInputStream(e).use { it.readBytes() }
                        val cleaned = BinaryXmlResourcePatcher.stripMonochromeFromAdaptiveIcon(origXml)
                        writer.writeEntry(e.name, cleaned, storeUncompressed = false)
                        iconsUpdated++
                        continue
                    }

                    val bytes = zf.getInputStream(e).use { it.readBytes() }
                    writer.writeEntry(e.name, bytes, storeUncompressed = (e.method == ZipEntry.STORED))
                }

                // Write updated resources.arsc + launcher foreground PNG(s)
                writer.writeEntry("resources.arsc", patchedArsc, storeUncompressed = true)
                for (fgPath in fgTargets) {
                    writer.writeEntry(fgPath, assets.launcherFgPng, storeUncompressed = true)
                    iconsUpdated++
                }

                // Refresh bundled track DB, covers & patch revision marker
                for ((name, bytes) in assets.assetsToBundle) {
                    val store = name.endsWith(".jpg") || name.endsWith(".png")
                    writer.writeEntry("assets/$name", bytes, storeUncompressed = store)
                }

                // Refresh native Rust Hi-Res DIRECT libs in monolithic base.apk
                if (!skipNativeLibsInBase && existingBaseAbis.isNotEmpty()) {
                    for ((libPath, bytes) in assets.nativeLibsToBundle) {
                        val abi = libPath.substringAfter("lib/").substringBefore("/")
                        if (abi in existingBaseAbis) {
                            writer.writeEntry(libPath, bytes, storeUncompressed = true)
                        }
                    }
                }

                if (useFullOverlay) {
                    val overflowToLast = ArrayList<com.android.tools.smali.dexlib2.iface.ClassDef>()
                    val ordered = dexNames.filter { it in dexesToRewrite && it != "classes7.dex" } + listOf("classes7.dex")
                    for ((idx, dn) in ordered.withIndex()) {
                        onProgress("Обновление $dn (${idx + 1}/${ordered.size}, 1-в-1 Rust + Liquid Glass)...")
                        val origBytes = zf.getInputStream(zf.getEntry(dn)).use { it.readBytes() }
                        val origDex = com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile(opcodes, origBytes)
                        val dropSet = removeFromDex[dn].orEmpty()
                        val toInject = ArrayList<com.android.tools.smali.dexlib2.iface.ClassDef>().apply {
                            addAll(overlayByDex[dn].orEmpty())
                            if (dn == "classes7.dex") addAll(overflowToLast)
                        }

                        fun assembleDex(includeInjected: Boolean): ByteArray {
                            val pool = com.android.tools.smali.dexlib2.writer.pool.DexPool(opcodes)
                            for (cls in origDex.classes) {
                                if (cls.type in allOverlayTypes || cls.type in dropSet || isOwnedRuntimeClass(cls.type)) {
                                    continue
                                }
                                pool.internClass(cls)
                            }
                            if (includeInjected) {
                                for (cls in toInject) {
                                    pool.internClass(cls)
                                }
                            }
                            val mem = com.android.tools.smali.dexlib2.writer.io.MemoryDataStore()
                            pool.writeTo(mem)
                            return mem.data.copyOf(mem.size)
                        }

                        val newDexBytes = if (dn != "classes7.dex") {
                            try {
                                val b = assembleDex(includeInjected = true)
                                overlayClassesApplied += toInject.size
                                b
                            } catch (_: Throwable) {
                                overflowToLast.addAll(toInject)
                                assembleDex(includeInjected = false)
                            }
                        } else {
                            val b = assembleDex(includeInjected = true)
                            overlayClassesApplied += toInject.size
                            b
                        }
                        writer.writeEntry(dn, newDexBytes, storeUncompressed = false)
                    }
                    runtimeUpdated = true
                } else if (targetRuntimeDexName != null && targetRuntimeDexFile != null) {
                    val newRuntimeDex = com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile(opcodes, assets.runtimeDex)
                    val pool = com.android.tools.smali.dexlib2.writer.pool.DexPool(opcodes)
                    for (cls in newRuntimeDex.classes) {
                        val isUniversalBridge = cls.type == "Lru/yandex/music/uncensored/UniversalBridge;" ||
                            cls.type.startsWith("Lru/yandex/music/uncensored/UniversalBridge$")
                        if (!hasUniversalProps && isUniversalBridge) continue
                        pool.internClass(cls)
                    }
                    for (cls in targetRuntimeDexFile.classes) {
                        if (!cls.type.startsWith("Lru/yandex/music/uncensored/")) {
                            pool.internClass(cls)
                        }
                    }
                    val mem = com.android.tools.smali.dexlib2.writer.io.MemoryDataStore()
                    pool.writeTo(mem)
                    writer.writeEntry(targetRuntimeDexName, mem.data.copyOf(mem.size), storeUncompressed = false)
                    runtimeUpdated = true
                }
            }
        }
        return if (overlayClassesApplied > 0) {
            "Обновлено 1-в-1 поверх: $overlayClassesApplied классов (Rust + Liquid Glass + EQ), иконки ($iconsUpdated) (${formatMb(outUnsignedBase.length())})"
        } else {
            val extra = if (runtimeUpdated) " + рантайм" else ""
            "Обновлено поверх: иконки ($iconsUpdated), база треков$extra (${formatMb(outUnsignedBase.length())})"
        }
    }

    private fun matchMipmapKey(entryName: String): String? {
        if (!entryName.startsWith("res/mipmap-")) return null
        val isRound = entryName.endsWith("/ic_launcher_round.webp")
        val isNormal = entryName.endsWith("/ic_launcher.webp")
        if (!isRound && !isNormal) return null
        val densities = listOf("xxxhdpi", "xxhdpi", "xhdpi", "hdpi", "mdpi")
        val density = densities.firstOrNull { entryName.contains("mipmap-$it") } ?: return null
        return if (isRound) "${density}_round" else density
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
            is SourceInput.AlreadyPatchedInPlace -> {
                val baseSrc = source.info.baseApkPath?.let { File(it) }
                    ?: throw IllegalStateException("Путь к установленной ЛЮДСКОЕ не найден")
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
        skipNativeLibsInBase: Boolean = false,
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

                    // 3. Add original ЛЮДСКОЕ assets, icons, and (when monolithic) native Hi-Res libs
                    for (a in manifest.adds) {
                        if (skipNativeLibsInBase && a.entry.startsWith("lib/") && a.entry.endsWith(".so")) {
                            continue
                        }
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

    private fun detectSplitAbi(splitFile: File): String? {
        return runCatching {
            ZipFile(splitFile).use { zf ->
                zf.entries().asSequence()
                    .map { it.name }
                    .firstOrNull { it.startsWith("lib/") && it.endsWith(".so") && it.count { c -> c == '/' } >= 2 }
                    ?.substringAfter("lib/")
                    ?.substringBefore("/")
            }
        }.getOrNull()
    }

    private fun repackAndAlignSplit(
        inputSplit: File,
        outputSplit: File,
        nativeLibsToBundle: Map<String, ByteArray> = emptyMap()
    ) {
        val splitAbi = detectSplitAbi(inputSplit)
        val extraLibPath = if (splitAbi != null) "lib/$splitAbi/liblyudskoe_hires.so" else null
        val extraLibBytes = if (extraLibPath != null) nativeLibsToBundle[extraLibPath] else null

        ZipFile(inputSplit).use { zf ->
            AlignedApkWriter(outputSplit).use { writer ->
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory || AlignedApkWriter.isSignatureEntry(e.name)) continue
                    if (extraLibPath != null && e.name == extraLibPath) continue
                    val bytes = zf.getInputStream(e).use { it.readBytes() }
                    writer.writeEntry(e.name, bytes, e.method == ZipEntry.STORED)
                }
                if (extraLibPath != null && extraLibBytes != null) {
                    writer.writeEntry(extraLibPath, extraLibBytes, storeUncompressed = true)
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
