package ru.tsifrokayf.lyudskoe.manager.patch

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.builder.BuilderInstruction
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21c
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction3rc
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction10x
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Field
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.iface.value.StringEncodedValue
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableField
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableTypeReference
import com.android.tools.smali.dexlib2.immutable.value.ImmutableStringEncodedValue
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import ru.tsifrokayf.lyudskoe.manager.apk.AlignedApkWriter
import java.io.File
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Version-independent on-device bytecode patcher for ANY Yandex Music APK (past, current, future).
 *
 * Uses structural/string fingerprinting via smali-dexlib2 (zero hardcoded obfuscated class names).
 * Automatically moves rewritten classes into a new classes{N+1}.dex alongside lyudskoe_runtime.dex
 * so it NEVER overflows the 65,535 method-reference limit in any original DEX file.
 */
object UniversalYandexPatcher {

    private const val MANAGER_CLS = "Lru/yandex/music/uncensored/UnCensoredManager;"
    private const val BRIDGE_CLS = "Lru/yandex/music/uncensored/UniversalBridge;"
    private const val LIQUID_CLS = "Lru/yandex/music/uncensored/LyudskoeLiquidEngine;"
    private const val TRACK_CLS = "Lru/yandex/music/data/audio/Track;"
    private const val COMPOSITE_TRACK_ID_CLS = "Lru/yandex/music/data/audio/CompositeTrackId;"
    private const val PLAYLIST_ID_ARG_CLS = "Lcom/yandex/music/screen/playlist/api/PlaylistScreenApi\$PlaylistIdArg;"
    private const val LYRICS_TRACK_INFO_CLS = "Lcom/yandex/music/shared/lyrics/api/LyricsReportBundle\$TrackInfo;"
    private const val FRAGMENT_CLS = "Landroidx/fragment/app/Fragment;"
    private const val RECYCLERVIEW_CLS = "Landroidx/recyclerview/widget/RecyclerView;"
    private const val BOTTOM_TABS_CLS = "Lcom/yandex/music/design/components/bottomtabs/MusicBottomTabsView;"

    data class UniversalAssets(
        val runtimeDex: ByteArray,
        val assetsToBundle: Map<String, ByteArray>,
        val launcherFgPng: ByteArray,
        val mipmapWebps: Map<String, ByteArray>, // density -> bytes ("mdpi", "mdpi_round", ...)
        val nativeLibsToBundle: Map<String, ByteArray> = emptyMap() // "lib/arm64-v8a/liblyudskoe_hires.so" -> bytes
    )

    data class PatchReport(
        val matchedHooks: List<String>,
        val skippedHooks: List<String>,
        val configProps: Properties
    )

    private data class Discovery(
        val config: Properties = Properties(),
        var trackIdType: String? = null,
        var qualityType: String? = null,
        var encInterfaceType: String? = null,
        var codecEnumType: String? = null,
        var trackDownloadDataClass: String? = null,
        var retryCheckFailClass: String? = null,
        var lyricsApiClass: String? = null,
        var appMetricaClass: String? = null,
        var collectionEmitClass: String? = null,
        var playlistLoaderClass: String? = null,
        var likesCenterClass: String? = null,
        var fallbackItemClass: String? = null,
        var unitClass: String = "Lkotlin/Unit;",
        var unitField: String = "a",
        val passportStringClasses: MutableSet<String> = LinkedHashSet(),
        // Full Hi-Res Audio + Rust 64-bit DSP / Pro EQ + Theme + Liquid Glass + Native Settings
        var audioTrackBuilderClass: String? = null,
        var audioTrackBuilderMethod: String? = null,
        var audioProcessorIface: String? = null,
        var audioProcessorChainClass: String? = null,
        val equalizerClickClasses: MutableSet<String> = LinkedHashSet(),
        var settingsRowClass: String? = null,
        var settingsToggleMethod: String? = null,
        var settingsClickMethod: String? = null,
        var settingsHeaderMethod: String? = null,
        var modifierIface: String? = null,
        var composerIface: String? = null,
        var settingsAboutClass: String? = null,
        var settingsAboutMethod: String? = null,
        var colorResourceClass: String? = null,
        var colorResourceMethod: String? = null,
        var fontProviderClass: String? = null,
        var fontFamilyClass: String? = null,
        var textStyleClass: String? = null,
        var composeScrollClass: String? = null,
        val edgePullClasses: MutableSet<String> = LinkedHashSet(),
        val mediaSessionCreateClasses: MutableSet<String> = LinkedHashSet(),
        val mediaSessionSetMetaClasses: MutableSet<String> = LinkedHashSet()
    )

    fun patchAnyBaseApk(
        inputBaseApk: File,
        outputUnsignedApk: File,
        assets: UniversalAssets,
        safeModeOnly: Boolean = false,
        onProgress: (String) -> Unit
    ): PatchReport {
        val opcodes = Opcodes.forApi(30) // DEX v039 (112-byte header, 100% compatible with Android 9-16!)
        val matched = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val discovery = Discovery()

        ZipFile(inputBaseApk).use { baseZip ->
            val dexNames = baseZip.entries().asSequence()
                .map { it.name }
                .filter { it.matches(Regex("classes\\d*\\.dex")) }
                .sortedWith(compareBy<String> { if (it == "classes.dex") 1 else it.removePrefix("classes").removeSuffix(".dex").toIntOrNull() ?: 999 })
                .toList()

            require(dexNames.isNotEmpty()) { "В base.apk не найдены DEX-файлы" }

            // PASS 1: Fast structural scan across all DEX files (1 DEX at a time to keep RAM low)
            onProgress("Анализ байткода (${dexNames.size} DEX-файлов)...")
            for ((idx, dexName) in dexNames.withIndex()) {
                onProgress("Сканирование $dexName (${idx + 1}/${dexNames.size})...")
                val dexBytes = baseZip.getInputStream(baseZip.getEntry(dexName)).use { it.readBytes() }
                val dex = DexBackedDexFile(opcodes, dexBytes)
                scanDexPass1(dex, discovery)
            }

            // PASS 1B: Secondary scan for Encryption.None, FileInfo, BaseAudioProcessor, DefaultAudioProcessorChain,
            // Modifier.Companion, SettingsAbout, and colorResource (now that Pass 1 types are known)
            for (dexName in dexNames) {
                val dexBytes = baseZip.getInputStream(baseZip.getEntry(dexName)).use { it.readBytes() }
                val dex = DexBackedDexFile(opcodes, dexBytes)
                scanDexPass1B(dex, discovery)
            }
            discovery.config.setProperty("kotlin.unitField", discovery.unitField)

            // Determine set of target class descriptors to rewrite & move to classes{N+1}.dex
            val targetsToRewrite = LinkedHashSet<String>().apply {
                add("Lru/yandex/music/YMApplication;")
                discovery.trackDownloadDataClass?.let { add(it) }
                discovery.retryCheckFailClass?.let { add(it) }
                discovery.lyricsApiClass?.let { add(it) }
                addAll(discovery.passportStringClasses)
                if (!safeModeOnly) {
                    add("Lru/yandex/music/catalog/playlist/screen/PlaylistScreenActivity;")
                    add(FRAGMENT_CLS)
                    add(RECYCLERVIEW_CLS)
                    add(BOTTOM_TABS_CLS)
                    discovery.appMetricaClass?.let { add(it) }
                    discovery.collectionEmitClass?.let { add(it) }
                    discovery.playlistLoaderClass?.let { add(it) }
                    discovery.likesCenterClass?.let { add(it) }
                    discovery.fallbackItemClass?.let { add(it) }
                    discovery.audioTrackBuilderClass?.let { add(it) }
                    discovery.audioProcessorChainClass?.let { add(it) }
                    addAll(discovery.equalizerClickClasses)
                    discovery.settingsAboutClass?.let { add(it) }
                    discovery.colorResourceClass?.let { add(it) }
                    discovery.fontProviderClass?.let { add(it) }
                    discovery.composeScrollClass?.let { add(it) }
                    addAll(discovery.edgePullClasses)
                    addAll(discovery.mediaSessionCreateClasses)
                    addAll(discovery.mediaSessionSetMetaClasses)
                }
            }

            // Patch AndroidManifest.xml + resources.arsc
            onProgress("Патчинг AndroidManifest.xml и resources.arsc...")
            val origManifest = baseZip.getInputStream(baseZip.getEntry("AndroidManifest.xml")).use { it.readBytes() }
            val patchedManifest = BinaryXmlResourcePatcher.patchManifest(origManifest)

            val origArsc = baseZip.getInputStream(baseZip.getEntry("resources.arsc")).use { it.readBytes() }
            val (patchedArsc, launcherFgPaths) = BinaryXmlResourcePatcher.patchResourcesArsc(origArsc)

            // PASS 2: Rewrite matched classes, drop them from original DEX, collect into new classes{N+1}.dex
            val movedPatchedClasses = mutableListOf<ClassDef>()
            val newDexIndex = dexNames.size + 1
            val newDexName = "classes$newDexIndex.dex"

            AlignedApkWriter(outputUnsignedApk).use { writer ->
                // Copy non-DEX, non-manifest, non-arsc entries (patching adaptive icons & mipmaps on the fly)
                val skipEntries = HashSet<String>().apply {
                    add("AndroidManifest.xml")
                    add("resources.arsc")
                    addAll(dexNames)
                    addAll(launcherFgPaths)
                    add("assets/lyudskoe_universal.properties")
                    for (k in assets.assetsToBundle.keys) add("assets/$k")
                    for (libPath in assets.nativeLibsToBundle.keys) add(libPath)
                }

                // Detect existing ABIs in base.apk (empty if ABI lives in split_config.<abi>.apk)
                val existingBaseAbis = baseZip.entries().asSequence()
                    .map { it.name }
                    .filter { it.startsWith("lib/") && it.count { c -> c == '/' } >= 2 }
                    .map { it.substringAfter("lib/").substringBefore("/") }
                    .toSet()

                val entries = baseZip.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory || AlignedApkWriter.isSignatureEntry(e.name)) continue
                    if (e.name in skipEntries) continue

                    // Replace launcher mipmaps dynamically regardless of -v4 suffix
                    val mipmapReplacement = matchLauncherMipmap(e.name, assets.mipmapWebps)
                    if (mipmapReplacement != null) {
                        writer.writeEntry(e.name, mipmapReplacement, storeUncompressed = true)
                        continue
                    }

                    // Strip <monochrome> from adaptive icon XMLs while keeping exact target resource IDs
                    if (e.name.startsWith("res/mipmap-anydpi") && e.name.endsWith(".xml") && e.name.contains("ic_launcher")) {
                        val origXml = baseZip.getInputStream(e).use { it.readBytes() }
                        val cleaned = BinaryXmlResourcePatcher.stripMonochromeFromAdaptiveIcon(origXml)
                        writer.writeEntry(e.name, cleaned, storeUncompressed = false)
                        continue
                    }

                    val bytes = baseZip.getInputStream(e).use { it.readBytes() }
                    writer.writeEntry(e.name, bytes, storeUncompressed = (e.method == ZipEntry.STORED))
                }

                // Write patched manifest & resources.arsc
                writer.writeEntry("AndroidManifest.xml", patchedManifest, storeUncompressed = false)
                writer.writeEntry("resources.arsc", patchedArsc, storeUncompressed = true)

                // Write custom launcher foreground PNG to ALL replaced paths in resources.arsc
                for (fgPath in launcherFgPaths) {
                    writer.writeEntry(fgPath, assets.launcherFgPng, storeUncompressed = true)
                }

                // Process DEX files 1 by 1
                for ((idx, dexName) in dexNames.withIndex()) {
                    val dexBytes = baseZip.getInputStream(baseZip.getEntry(dexName)).use { it.readBytes() }
                    val dex = DexBackedDexFile(opcodes, dexBytes)
                    val hitsInThisDex = dex.classes.filter { it.type in targetsToRewrite }

                    if (hitsInThisDex.isEmpty()) {
                        // Untouched DEX -> copy raw bytes at maximum speed!
                        writer.writeEntry(dexName, dexBytes, storeUncompressed = false)
                        continue
                    }

                    onProgress("Патчинг $dexName (${hitsInThisDex.size} классов)...")
                    val rewrittenMap = LinkedHashMap<String, ClassDef>()
                    for (cls in hitsInThisDex) {
                        val rewritten = rewriteClass(cls, discovery, matched, skipped)
                        if (rewritten != null) {
                            rewrittenMap[cls.type] = rewritten
                        }
                    }

                    // Keep YMApplication in primary classes.dex if it fits (safer for EMUI / older MultiDex!),
                    // move all other rewritten classes to classes{N+1}.dex to prevent 65K overflow.
                    val keepInPlace = if (dexName == "classes.dex" && "Lru/yandex/music/YMApplication;" in rewrittenMap) {
                        setOf("Lru/yandex/music/YMApplication;")
                    } else {
                        emptySet()
                    }

                    fun buildDexBytes(inPlace: Set<String>): ByteArray {
                        val pool = DexPool(opcodes)
                        for (cls in dex.classes) {
                            when {
                                cls.type in inPlace -> pool.internClass(rewrittenMap[cls.type]!!)
                                cls.type in rewrittenMap -> Unit // moved to classes{N+1}.dex
                                else -> pool.internClass(cls)
                            }
                        }
                        val store = MemoryDataStore()
                        pool.writeTo(store)
                        return store.data.copyOf(store.size)
                    }

                    val finalDexBytes = try {
                        val b = buildDexBytes(keepInPlace)
                        for ((t, c) in rewrittenMap) {
                            if (t !in keepInPlace) movedPatchedClasses.add(c)
                        }
                        b
                    } catch (_: Throwable) {
                        // Fallback if classes.dex hit 65K limit: move YMApplication too
                        val b = buildDexBytes(emptySet())
                        movedPatchedClasses.addAll(rewrittenMap.values)
                        b
                    }
                    writer.writeEntry(dexName, finalDexBytes, storeUncompressed = false)
                }

                // Build brand-new classes{N+1}.dex containing lyudskoe_runtime.dex + all rewritten classes
                onProgress("Сборка $newDexName (${movedPatchedClasses.size} хуков + runtime)...")
                val runtimeDex = DexBackedDexFile(opcodes, assets.runtimeDex)
                val extraPool = DexPool(opcodes)
                for (cls in runtimeDex.classes) {
                    extraPool.internClass(cls)
                }
                for (cls in movedPatchedClasses) {
                    extraPool.internClass(cls)
                }
                val extraStore = MemoryDataStore()
                extraPool.writeTo(extraStore)
                writer.writeEntry(newDexName, extraStore.data.copyOf(extraStore.size), storeUncompressed = false)

                // Write assets/lyudskoe_universal.properties + bundled track DB & covers
                val propsOut = java.io.ByteArrayOutputStream()
                discovery.config.store(propsOut, "Generated on-device by ЛЮДСКОЕ Manager Universal Patcher")
                writer.writeEntry("assets/lyudskoe_universal.properties", propsOut.toByteArray(), storeUncompressed = false)

                for ((name, bytes) in assets.assetsToBundle) {
                    val store = name.endsWith(".jpg") || name.endsWith(".png")
                    writer.writeEntry("assets/$name", bytes, storeUncompressed = store)
                }

                // Bundle native Hi-Res DIRECT libraries into monolithic base.apk (for split APKs, LyudskoePatcher injects into the ABI split)
                if (existingBaseAbis.isNotEmpty()) {
                    for ((libPath, bytes) in assets.nativeLibsToBundle) {
                        val abi = libPath.substringAfter("lib/").substringBefore("/")
                        if (abi in existingBaseAbis) {
                            writer.writeEntry(libPath, bytes, storeUncompressed = true)
                        }
                    }
                }
            }
        }

        require(matched.any { it.startsWith("TrackDownloadData") }) {
            "Не удалось найти ключевой класс воспроизведения (TrackDownloadData) в этой версии Яндекс Музыки."
        }

        return PatchReport(matched, skipped, discovery.config)
    }

    private fun matchLauncherMipmap(entryName: String, mipmaps: Map<String, ByteArray>): ByteArray? {
        if (!entryName.startsWith("res/mipmap-")) return null
        val isRound = entryName.endsWith("/ic_launcher_round.webp")
        val isNormal = entryName.endsWith("/ic_launcher.webp")
        if (!isRound && !isNormal) return null
        val densities = listOf("xxxhdpi", "xxhdpi", "xhdpi", "hdpi", "mdpi")
        val density = densities.firstOrNull { entryName.contains("mipmap-$it") } ?: return null
        val key = if (isRound) "${density}_round" else density
        return mipmaps[key]
    }

    // -----------------------------------------------------------------------
    // Pass 1: Structural & String Fingerprinting
    // -----------------------------------------------------------------------

    private fun scanDexPass1(dex: DexBackedDexFile, d: Discovery) {
        for (cls in dex.classes) {
            val type = cls.type
            if (type.startsWith("Lru/yandex/music/uncensored/")) continue

            // Detect kotlin.Unit singleton field name (a or INSTANCE)
            if (type == "Lkotlin/Unit;") {
                val sf = cls.staticFields.firstOrNull { it.type == "Lkotlin/Unit;" }
                if (sf != null) d.unitField = sf.name
            }

            // Detect Compose mutableStateOf(Object) -> MutableState
            if (d.config.getProperty("composeMutableState.class") == null && type.startsWith("Landroidx/compose/runtime/")) {
                for (m in cls.directMethods) {
                    val p = m.parameterTypes
                    if (m.name != "<init>" && m.name != "<clinit>" &&
                        (m.accessFlags and 0x8) != 0 &&
                        p.size == 1 && p[0].toString() == "Ljava/lang/Object;" &&
                        m.returnType.startsWith("L") && m.returnType != "Ljava/lang/Object;"
                    ) {
                        d.config.setProperty("composeMutableState.class", descToClassName(type))
                        d.config.setProperty("composeMutableState.method", m.name)
                        break
                    }
                }
            }

            // Detect ExoPlayer AudioProcessor interface structurally
            if (d.audioProcessorIface == null && (cls.accessFlags and 0x200) != 0) {
                val hasEmptyBuf = cls.staticFields.any { it.type == "Ljava/nio/ByteBuffer;" }
                if (hasEmptyBuf) {
                    val vms = cls.virtualMethods.toList()
                    val hasFlush = vms.any { it.name == "flush" && it.parameterTypes.isEmpty() && it.returnType == "V" }
                    val hasReset = vms.any { it.name == "reset" && it.parameterTypes.isEmpty() && it.returnType == "V" }
                    val hasQueueIn = vms.any { it.parameterTypes.size == 1 && it.parameterTypes[0].toString() == "Ljava/nio/ByteBuffer;" && it.returnType == "V" }
                    val hasGetOut = vms.any { it.parameterTypes.isEmpty() && it.returnType == "Ljava/nio/ByteBuffer;" }
                    val boolCount = vms.count { it.parameterTypes.isEmpty() && it.returnType == "Z" }
                    if (hasFlush && hasReset && hasQueueIn && hasGetOut && boolCount == 2) {
                        d.audioProcessorIface = type
                    }
                }
            }

            // Detect Settings Row Composables (Toggle + Click + Header on same class)
            if (d.settingsRowClass == null) {
                val toggleM = cls.directMethods.firstOrNull { m ->
                    val p = m.parameterTypes
                    (m.accessFlags and 0x8) != 0 && m.returnType == "V" && p.size == 7 &&
                        p[0].toString() == "Ljava/lang/String;" &&
                        p[1].toString() == "Ljava/lang/String;" &&
                        p[2].toString() == "Z" &&
                        p[3].toString() == "Lkotlin/jvm/functions/Function1;" &&
                        p[4].toString().startsWith("L") &&
                        p[5].toString().startsWith("L") &&
                        p[6].toString() == "I"
                }
                if (toggleM != null) {
                    val modType = toggleM.parameterTypes[4].toString()
                    val compType = toggleM.parameterTypes[5].toString()
                    val clickM = cls.directMethods.firstOrNull { m ->
                        val p = m.parameterTypes
                        (m.accessFlags and 0x8) != 0 && m.returnType == "V" && p.size == 8 &&
                            p[0].toString() == "Ljava/lang/String;" &&
                            p[1].toString() == "Ljava/lang/String;" &&
                            p[2].toString() == "Lkotlin/jvm/functions/Function0;" &&
                            p[3].toString() == modType &&
                            p[4].toString() == "Ljava/lang/Integer;" &&
                            p[5].toString() == compType &&
                            p[6].toString() == "I" &&
                            p[7].toString() == "I"
                    }
                    val headerM = cls.directMethods.firstOrNull { m ->
                        val p = m.parameterTypes
                        (m.accessFlags and 0x8) != 0 && m.returnType == "V" && p.size == 4 &&
                            p[0].toString() == "I" &&
                            p[1].toString() == compType &&
                            p[2].toString() == modType &&
                            p[3].toString() == "Ljava/lang/String;"
                    }
                    if (clickM != null && headerM != null) {
                        d.settingsRowClass = type
                        d.settingsToggleMethod = toggleM.name
                        d.settingsClickMethod = clickM.name
                        d.settingsHeaderMethod = headerM.name
                        d.modifierIface = modType
                        d.composerIface = compType
                        d.config.setProperty("settingsRow.class", descToClassName(type))
                        d.config.setProperty("settingsRow.toggleMethod", toggleM.name)
                        d.config.setProperty("settingsRow.clickMethod", clickM.name)
                        d.config.setProperty("settingsRow.headerMethod", headerM.name)
                    }
                }
            }

            // Detect Typography / FontProvider class (0 instance fields, 11..18 static no-arg methods returning same TextStyle)
            if (d.fontProviderClass == null && cls.instanceFields.none()) {
                val sfCount = cls.staticFields.count()
                if (sfCount in 1..10) {
                    val noArgStatics = cls.directMethods.filter {
                        (it.accessFlags and 0x8) != 0 &&
                            it.name != "<clinit>" &&
                            it.parameterTypes.isEmpty() &&
                            it.returnType.startsWith("L")
                    }
                    if (noArgStatics.size in 11..18) {
                        val rt = noArgStatics.first().returnType
                        if (noArgStatics.all { it.returnType == rt }) {
                            // Verify constructor call has FontFamily at param index 5
                            val firstImpl = noArgStatics.first().implementation
                            val fontFam = firstImpl?.instructions?.firstNotNullOfOrNull { ins ->
                                if ((ins.opcode == Opcode.INVOKE_DIRECT || ins.opcode == Opcode.INVOKE_DIRECT_RANGE) &&
                                    ins is ReferenceInstruction
                                ) {
                                    val mr = ins.reference as MethodReference
                                    if (mr.definingClass == rt && mr.name == "<init>" && mr.parameterTypes.size >= 10 &&
                                        mr.parameterTypes[0].toString() == "J" && mr.parameterTypes[1].toString() == "J" &&
                                        mr.parameterTypes[5].toString().startsWith("L")
                                    ) {
                                        mr.parameterTypes[5].toString()
                                    } else null
                                } else null
                            }
                            if (fontFam != null) {
                                d.fontProviderClass = type
                                d.textStyleClass = rt
                                d.fontFamilyClass = fontFam
                                d.config.setProperty("fontFamily.class", descToClassName(fontFam))
                                d.config.setProperty("fontFamily.sansField", "b")
                            }
                        }
                    }
                }
            }

            // Detect Compose ScrollableState.dispatchRawDelta(F)F implementation
            if (d.composeScrollClass == null &&
                cls.superclass == "Ljava/lang/Object;" &&
                cls.interfaces.size == 1 &&
                cls.instanceFields.count() == 1 &&
                cls.virtualMethods.count() == 1
            ) {
                val vm = cls.virtualMethods.first()
                if (vm.parameterTypes.size == 1 && vm.parameterTypes[0].toString() == "F" && vm.returnType == "F") {
                    val callsFloatValueOf = vm.implementation?.instructions?.any { ins ->
                        ins is ReferenceInstruction && ins.reference is MethodReference &&
                            (ins.reference as MethodReference).let {
                                it.definingClass == "Ljava/lang/Float;" && it.name == "valueOf"
                            }
                    } == true
                    if (callsFloatValueOf) {
                        d.composeScrollClass = type
                    }
                }
            }

            // Detect Passport hardcoded string constant
            if (type.startsWith("Landroidx/core/app/") || type.startsWith("Lcom/yandex/passport/")) {
                val hasPassportField = cls.staticFields.any {
                    (it.initialValue as? StringEncodedValue)?.value == "com.yandex.passport"
                }
                if (hasPassportField) {
                    d.passportStringClasses.add(type)
                }
            }

            // Detect PlaylistLoader (method taking (Z, Z, PlaylistScreenApi$PlaylistIdArg))
            if (d.playlistLoaderClass == null) {
                val hasLoader = cls.virtualMethods.any { m ->
                    val p = m.parameterTypes
                    p.size == 3 && p[0].toString() == "Z" && p[1].toString() == "Z" && p[2].toString() == PLAYLIST_ID_ARG_CLS
                }
                if (hasLoader) {
                    d.playlistLoaderClass = type
                    inspectPlaylistLoader(cls, d)
                }
            }

            // Fast string & method-reference scan across methods
            var hasTrackDownloadData = false
            var hasRetryCheckFail = false
            var hasLyricsSecret = false
            var hasAppMetricaStr = false
            var hasCollectionEmitStr = false
            var hasLikesCenter1 = false
            var hasLikesCenter2 = false
            var hasFallbackItem = false
            var hasEqIntentStr = false

            for (m in cls.methods) {
                val impl = m.implementation ?: continue
                val mParams = m.parameterTypes
                val isEdgeSig = (m.accessFlags and 0x8) != 0 && m.returnType == "F" &&
                    mParams.size == 3 && mParams[0].toString() == "Landroid/widget/EdgeEffect;" &&
                    mParams[1].toString() == "F" && mParams[2].toString() == "F"
                val isMediaCreateSig = m.returnType == "Landroid/media/session/MediaSession;"
                val isMediaSetMetaSig = m.returnType == "V" && mParams.size == 1 &&
                    mParams[0].toString().contains("MediaMetadata")
                val isAtBuilderSig = m.returnType == "Landroid/media/AudioTrack;" &&
                    mParams.size == 3 && mParams[2].toString() == "I"

                for (ins in impl.instructions) {
                    if (ins.opcode == Opcode.CONST_STRING || ins.opcode == Opcode.CONST_STRING_JUMBO) {
                        val s = ((ins as ReferenceInstruction).reference as StringReference).string
                        when {
                            s == "TrackDownloadData(track=" -> hasTrackDownloadData = true
                            s == "RetryCheckFail" -> hasRetryCheckFail = true
                            s == "p93jhgh689SBReK6ghtw62" -> hasLyricsSecret = true
                            s == "Session auto tracking enabled" -> hasAppMetricaStr = true
                            s.startsWith("onArtistsTopOnboardingActionClicked") -> hasCollectionEmitStr = true
                            s == "TrackLikesCenterImpl" -> hasLikesCenter1 = true
                            s == "Initializing track likes from DB" -> hasLikesCenter2 = true
                            s.startsWith("[connect][key-not-found] FallbackItem(playableId=") -> hasFallbackItem = true
                            s == "android.media.action.DISPLAY_AUDIO_EFFECT_CONTROL_PANEL" -> hasEqIntentStr = true
                        }
                    } else if (ins is ReferenceInstruction && ins.reference is MethodReference) {
                        val mr = ins.reference as MethodReference
                        if (isAtBuilderSig && d.audioTrackBuilderClass == null &&
                            mr.definingClass == "Landroid/media/AudioTrack\$Builder;" && mr.name == "build"
                        ) {
                            d.audioTrackBuilderClass = type
                            d.audioTrackBuilderMethod = m.name
                        } else if (isEdgeSig && mr.definingClass == "Landroid/widget/EdgeEffect;" && mr.name == "onPullDistance") {
                            d.edgePullClasses.add(type)
                        } else if (isMediaCreateSig && mr.definingClass == "Landroid/media/session/MediaSession;" && mr.name == "<init>") {
                            d.mediaSessionCreateClasses.add(type)
                        } else if (isMediaSetMetaSig && mr.definingClass == "Landroid/media/session/MediaSession;" && mr.name == "setMetadata") {
                            d.mediaSessionSetMetaClasses.add(type)
                        }
                    }
                }
            }

            if (hasTrackDownloadData && d.trackDownloadDataClass == null) {
                d.trackDownloadDataClass = type
                inspectTrackDownloadData(cls, d)
            }
            if (hasRetryCheckFail && d.retryCheckFailClass == null) {
                d.retryCheckFailClass = type
            }
            if (hasLyricsSecret && type.startsWith("Lcom/yandex/music/shared/lyrics/api/") && d.lyricsApiClass == null) {
                d.lyricsApiClass = type
                inspectLyricsClass(cls, d)
            }
            if (hasAppMetricaStr && type.startsWith("Lio/appmetrica/analytics/impl/") && d.appMetricaClass == null) {
                d.appMetricaClass = type
            }
            if (hasCollectionEmitStr && d.collectionEmitClass == null) {
                val hasEmit = cls.virtualMethods.any { it.name == "emit" && it.parameterTypes.size == 2 }
                if (hasEmit) d.collectionEmitClass = type
            }
            if (hasLikesCenter1 && hasLikesCenter2 && d.likesCenterClass == null) {
                d.likesCenterClass = type
                inspectLikesCenter(cls, d)
            }
            if (hasFallbackItem && d.fallbackItemClass == null) {
                d.fallbackItemClass = type
            }
            if (hasEqIntentStr) {
                d.equalizerClickClasses.add(type)
            }
        }
    }

    private fun scanDexPass1B(dex: DexBackedDexFile, d: Discovery) {
        val encIface = d.encInterfaceType
        val qualType = d.qualityType
        val codecType = d.codecEnumType
        val apIface = d.audioProcessorIface
        val apArrayType = apIface?.let { "[$it" }
        val modIface = d.modifierIface
        val compIface = d.composerIface
        val rowCls = d.settingsRowClass
        val toggleName = d.settingsToggleMethod
        val clickName = d.settingsClickMethod

        for (cls in dex.classes) {
            if (cls.type.startsWith("Lru/yandex/music/uncensored/")) continue

            // Find Encryption.None singleton (implements encIface or extends encIface, 0 instance fields, 1 static self-field)
            if (encIface != null && d.config.getProperty("noneEncryption.class") == null) {
                val matchesEnc = cls.superclass == encIface || cls.interfaces.contains(encIface)
                if (matchesEnc && cls.instanceFields.none()) {
                    val singleton = cls.staticFields.firstOrNull { it.type == cls.type }
                    if (singleton != null) {
                        d.config.setProperty("noneEncryption.class", descToClassName(cls.type))
                        d.config.setProperty("noneEncryption.field", singleton.name)
                    }
                }
            }

            // Find FileInfo (hnf): 7..9 instance fields containing qualityType, codecType, encIface, I, Z, String, List
            if (encIface != null && qualType != null && codecType != null && d.config.getProperty("fileInfo.class") == null) {
                val fields = cls.instanceFields.toList()
                if (fields.size in 7..9) {
                    val types = fields.map { it.type }.toSet()
                    if (qualType in types && codecType in types && encIface in types &&
                        "I" in types && "Z" in types && "Ljava/lang/String;" in types && "Ljava/util/List;" in types
                    ) {
                        d.config.setProperty("fileInfo.class", descToClassName(cls.type))
                    }
                }
            }

            // Find lyricsMajor.class from lyricsDownloadInfo's 5th field (non-primitive, non-String, non-List)
            val dlClassName = d.config.getProperty("lyricsDownloadInfo.class")
            if (dlClassName != null && d.config.getProperty("lyricsMajor.class") == null && descToClassName(cls.type) == dlClassName) {
                val majorField = cls.instanceFields.firstOrNull { f ->
                    val t = f.type
                    t.startsWith("L") && t != "Ljava/lang/String;" && t != "Ljava/util/List;" && t != "Ljava/util/ArrayList;"
                }
                if (majorField != null) {
                    d.config.setProperty("lyricsMajor.class", descToClassName(majorField.type))
                }
            }

            // Find BaseAudioProcessor (abstract class implementing AudioProcessor) to map isActive vs isEnded
            if (apIface != null && d.config.getProperty("audioProcessor.isActive") == null &&
                (cls.accessFlags and 0x400) != 0 && cls.interfaces.contains(apIface)
            ) {
                val boolMethods = cls.virtualMethods.filter { it.parameterTypes.isEmpty() && it.returnType == "Z" }.toList()
                if (boolMethods.size == 2) {
                    val endedM = boolMethods.firstOrNull { m ->
                        m.implementation?.instructions?.any { it.opcode == Opcode.IGET_BOOLEAN } == true
                    }
                    val activeM = boolMethods.firstOrNull { it != endedM }
                    if (endedM != null && activeM != null) {
                        d.config.setProperty("audioProcessor.isActive", activeM.name)
                        d.config.setProperty("audioProcessor.isEnded", endedM.name)
                    }
                }
            }

            // Find DefaultAudioProcessorChain.<init>([L<AudioProcessor>;)V calling System.arraycopy
            if (apArrayType != null && d.audioProcessorChainClass == null) {
                val hasChainCtor = cls.directMethods.any { m ->
                    m.name == "<init>" && m.parameterTypes.size == 1 && m.parameterTypes[0].toString() == apArrayType &&
                        m.implementation?.instructions?.any { ins ->
                            ins is ReferenceInstruction && ins.reference is MethodReference &&
                                (ins.reference as MethodReference).let {
                                    it.definingClass == "Ljava/lang/System;" && it.name == "arraycopy"
                                }
                        } == true
                }
                if (hasChainCtor) {
                    d.audioProcessorChainClass = cls.type
                }
            }

            // Find Modifier.Companion (implements modifierIface, 0 instance fields, 1 static self-field)
            if (modIface != null && d.config.getProperty("modifier.companionClass") == null &&
                cls.interfaces.contains(modIface) && cls.instanceFields.none()
            ) {
                val sf = cls.staticFields.firstOrNull { it.type == cls.type }
                if (sf != null) {
                    d.config.setProperty("modifier.companionClass", descToClassName(cls.type))
                    d.config.setProperty("modifier.companionField", sf.name)
                }
            }

            // Find SettingsAbout section composable (calls SettingsToggleRow 1x and SettingsClickRow 3x)
            if (rowCls != null && toggleName != null && clickName != null && d.settingsAboutClass == null) {
                for (m in cls.directMethods) {
                    if ((m.accessFlags and 0x8) == 0 || m.returnType != "V") continue
                    val impl = m.implementation ?: continue
                    var toggleHits = 0
                    var clickHits = 0
                    for (ins in impl.instructions) {
                        if ((ins.opcode == Opcode.INVOKE_STATIC || ins.opcode == Opcode.INVOKE_STATIC_RANGE) &&
                            ins is ReferenceInstruction && ins.reference is MethodReference
                        ) {
                            val mr = ins.reference as MethodReference
                            if (mr.definingClass == rowCls) {
                                if (mr.name == toggleName) toggleHits++
                                else if (mr.name == clickName) clickHits++
                            }
                        }
                    }
                    if (toggleHits == 1 && clickHits == 3) {
                        d.settingsAboutClass = cls.type
                        d.settingsAboutMethod = m.name
                        break
                    }
                }
            }

            // Find Compose colorResource(I, Composer)J calling getColor
            if (compIface != null && d.colorResourceClass == null) {
                for (m in cls.directMethods) {
                    val p = m.parameterTypes
                    if ((m.accessFlags and 0x8) != 0 && m.returnType == "J" &&
                        p.size == 2 && p[0].toString() == "I" && p[1].toString() == compIface
                    ) {
                        val callsGetColor = m.implementation?.instructions?.any { ins ->
                            ins is ReferenceInstruction && ins.reference is MethodReference &&
                                (ins.reference as MethodReference).name == "getColor"
                        } == true
                        if (callsGetColor) {
                            d.colorResourceClass = cls.type
                            d.colorResourceMethod = m.name
                            break
                        }
                    }
                }
            }
        }
    }

    private fun inspectTrackDownloadData(cls: ClassDef, d: Discovery) {
        d.config.setProperty("trackDownloadData.class", descToClassName(cls.type))
        val fields = cls.instanceFields.toList()
        // Order in TrackDownloadData: track, quality, uri, encryptionKey, gain, codec, bitrate, realQuality, strmUrls, loudness
        val uriIdx = fields.indexOfFirst { it.type == "Landroid/net/Uri;" }
        val gainIdx = fields.indexOfFirst { it.type == "Z" }
        val bitrateIdx = fields.indexOfFirst { it.type == "I" }
        val strmIdx = fields.indexOfFirst { it.type == "Ljava/util/ArrayList;" || it.type == "Ljava/util/List;" }

        if (fields.isNotEmpty()) {
            d.trackIdType = fields[0].type
            d.config.setProperty("trackDownloadData.trackField", fields[0].name)
        }
        if (fields.size > 1) {
            d.qualityType = fields[1].type
        }
        if (uriIdx >= 0) {
            d.config.setProperty("trackDownloadData.uriField", fields[uriIdx].name)
            if (uriIdx + 1 < fields.size) {
                d.encInterfaceType = fields[uriIdx + 1].type
                d.config.setProperty("trackDownloadData.encField", fields[uriIdx + 1].name)
            }
        }
        if (gainIdx >= 0) {
            d.config.setProperty("trackDownloadData.gainField", fields[gainIdx].name)
            if (gainIdx + 1 < fields.size) {
                d.codecEnumType = fields[gainIdx + 1].type
                d.config.setProperty("trackDownloadData.codecField", fields[gainIdx + 1].name)
                d.config.setProperty("codecEnum.class", descToClassName(fields[gainIdx + 1].type))
            }
        }
        if (bitrateIdx >= 0) {
            d.config.setProperty("trackDownloadData.bitrateField", fields[bitrateIdx].name)
        }
        if (strmIdx >= 0) {
            d.config.setProperty("trackDownloadData.strmUrlsField", fields[strmIdx].name)
        }
    }

    private fun inspectLyricsClass(cls: ClassDef, d: Discovery) {
        for (m in cls.methods) {
            val impl = m.implementation ?: continue
            val params = m.parameterTypes
            if (params.size == 3 && params[0].toString() == "Ljava/lang/String;") {
                d.config.setProperty("lyricsFormat.class", descToClassName(params[1].toString()))
            }
            for (ins in impl.instructions) {
                if (ins.opcode == Opcode.INVOKE_STATIC || ins.opcode == Opcode.INVOKE_STATIC_RANGE) {
                    val mr = (ins as ReferenceInstruction).reference as MethodReference
                    val mp = mr.parameterTypes
                    if (mp.size == 4 && mp[0].toString() == LYRICS_TRACK_INFO_CLS && mp[3].toString() == "Ljava/lang/String;") {
                        d.config.setProperty("lyricsParser.class", descToClassName(mr.definingClass))
                        d.config.setProperty("lyricsParser.method", mr.name)
                        d.config.setProperty("lyricsDownloadInfo.class", descToClassName(mp[1].toString()))
                        d.config.setProperty("lyricsFormat.class", descToClassName(mp[2].toString()))
                    }
                }
                if (ins.opcode == Opcode.INVOKE_DIRECT) {
                    val mr = (ins as ReferenceInstruction).reference as MethodReference
                    if (mr.name == "<init>" && mr.parameterTypes.size == 1 &&
                        mr.parameterTypes[0].toString() == "Ljava/lang/Object;" &&
                        mr.definingClass != "Ljava/lang/Object;"
                    ) {
                        // Candidate Ok(Object) wrapper in lyrics flow
                        if (d.config.getProperty("lyricsOk.class") == null) {
                            d.config.setProperty("lyricsOk.class", descToClassName(mr.definingClass))
                        }
                    }
                    // Discover lyricsMajor via twl.<init>(int, String, String, List/ArrayList, major)
                    val dlClass = d.config.getProperty("lyricsDownloadInfo.class")
                    if (dlClass != null && descToClassName(mr.definingClass) == dlClass && mr.name == "<init>" && mr.parameterTypes.size >= 5) {
                        d.config.setProperty("lyricsMajor.class", descToClassName(mr.parameterTypes[4].toString()))
                    }
                }
            }
        }
    }

    private fun inspectPlaylistLoader(cls: ClassDef, d: Discovery) {
        // Look at static method f(r1t) -> x7t (wraps full playlist into Loaded state v7t)
        for (m in cls.directMethods) {
            if (m.parameterTypes.size == 1 && m.name != "<init>" && m.name != "<clinit>") {
                val impl = m.implementation ?: continue
                for (ins in impl.instructions) {
                    if (ins.opcode == Opcode.INVOKE_DIRECT) {
                        val mr = (ins as ReferenceInstruction).reference as MethodReference
                        if (mr.name == "<init>" && mr.parameterTypes.size == 1 && mr.parameterTypes[0].toString() == m.parameterTypes[0].toString()) {
                            d.config.setProperty("playlistFull.class", descToClassName(m.parameterTypes[0].toString()))
                            d.config.setProperty("playlistLoaded.class", descToClassName(mr.definingClass))
                            break
                        }
                    }
                }
            }
        }
        // Look at virtual method b(Z, Z, PlaylistIdArg) for Flow return interface + optional flowOf
        for (m in cls.virtualMethods) {
            val p = m.parameterTypes
            if (p.size == 3 && p[0].toString() == "Z" && p[1].toString() == "Z" && p[2].toString() == PLAYLIST_ID_ARG_CLS) {
                d.config.setProperty("flowInterface.class", descToClassName(m.returnType))
                val impl = m.implementation ?: continue
                val insns = impl.instructions.toList()
                for (i in insns.indices) {
                    val ins = insns[i]
                    if (ins.opcode == Opcode.INVOKE_DIRECT) {
                        val mr = (ins as ReferenceInstruction).reference as MethodReference
                        if (mr.name == "<init>" && mr.parameterTypes.size == 2 &&
                            mr.parameterTypes[0].toString() == "I" && mr.parameterTypes[1].toString() == "Ljava/lang/Object;"
                        ) {
                            d.config.setProperty("flowOf.class", descToClassName(mr.definingClass))
                            // Look backwards up to 4 instructions for const/4 or const/16 setting kindInt
                            for (j in (i - 1) downTo maxOf(0, i - 5)) {
                                val prev = insns[j]
                                if (prev is WideLiteralInstruction) {
                                    d.config.setProperty("flowOf.kindInt", prev.wideLiteral.toInt().toString())
                                    break
                                }
                            }
                            break
                        }
                    }
                }
            }
        }
    }

    private fun inspectLikesCenter(cls: ClassDef, d: Discovery) {
        for (m in cls.virtualMethods) {
            val p = m.parameterTypes
            if (p.size == 4 && p[0].toString() == TRACK_CLS && p[2].toString() == "J") {
                d.config.setProperty("likeStatus.class", descToClassName(p[1].toString()))
                break
            }
        }
    }

    // -----------------------------------------------------------------------
    // Pass 2: Surgical Bytecode Rewriting
    // -----------------------------------------------------------------------

    private fun rewriteClass(
        cls: ClassDef,
        d: Discovery,
        matched: MutableList<String>,
        skipped: MutableList<String>
    ): ClassDef? {
        val type = cls.type
        var modified = false

        // 1. Passport static string fields
        val newStaticFields = cls.staticFields.map { f ->
            if (type in d.passportStringClasses && (f.initialValue as? StringEncodedValue)?.value == "com.yandex.passport") {
                modified = true
                if ("PassportAccountType" !in matched) matched.add("PassportAccountType")
                ImmutableField(
                    f.definingClass,
                    f.name,
                    f.type,
                    f.accessFlags,
                    ImmutableStringEncodedValue("com.yandex.passport.wl.lyudskoe"),
                    f.annotations,
                    f.hiddenApiRestrictions
                )
            } else {
                f
            }
        }

        val newDirectMethods = cls.directMethods.map { m ->
            var cur = m
            if (type == d.trackDownloadDataClass && m.name == "<init>") {
                val patched = hookTrackDownloadDataCtor(cur)
                if (patched != null) {
                    cur = patched
                    modified = true
                    matched.add("TrackDownloadData (${descToClassName(type)})")
                }
            }
            if (type == d.playlistLoaderClass && m.parameterTypes.size == 1 &&
                descToClassName(m.parameterTypes[0].toString()) == d.config.getProperty("playlistFull.class")
            ) {
                val patched = hookMergeLocalLikes(cur)
                if (patched != null) {
                    cur = patched
                    modified = true
                    matched.add("LocalLikesPlaylistMerge (${descToClassName(type)})")
                }
            }
            if (type == d.fallbackItemClass) {
                val patched = hookFallbackItemTrack(cur)
                if (patched != null) {
                    cur = patched
                    modified = true
                    matched.add("FallbackItemRestore (${descToClassName(type)})")
                }
            }
            if (type in d.passportStringClasses) {
                val patched = replaceStringLiteral(cur, "com.yandex.passport", "com.yandex.passport.wl.lyudskoe")
                if (patched != null) {
                    cur = patched
                    modified = true
                }
            }
            if (type == d.audioProcessorChainClass && m.name == "<init>" &&
                d.audioProcessorIface != null && m.parameterTypes.size == 1 &&
                m.parameterTypes[0].toString() == "[${d.audioProcessorIface}"
            ) {
                val patched = hookAudioProcessorChainCtor(cur, "[${d.audioProcessorIface}")
                if (patched != null) {
                    cur = patched
                    modified = true
                    matched.add("RustHiResDSP (${descToClassName(type)})")
                }
            }
            if (type == d.audioTrackBuilderClass && m.name == d.audioTrackBuilderMethod) {
                val patched = hookAudioTrackBuilder(cur)
                if (patched != null) {
                    cur = patched
                    modified = true
                    matched.add("HiResAudioTrack (${descToClassName(type)})")
                }
            }
            if (type in d.equalizerClickClasses) {
                val patched = hookEqualizerClick(cur, d)
                if (patched != null) {
                    cur = patched
                    modified = true
                    if (matched.none { it.startsWith("ProEqualizerClick") }) {
                        matched.add("ProEqualizerClick (${descToClassName(type)})")
                    }
                }
            }
            if (type == d.settingsAboutClass && m.name == d.settingsAboutMethod) {
                val patched = hookSettingsAbout(cur, d)
                if (patched != null) {
                    cur = patched
                    modified = true
                    matched.add("NativeSettingsSection (${descToClassName(type)})")
                }
            }
            if (type == d.colorResourceClass && m.name == d.colorResourceMethod) {
                val patched = hookColorResource(cur)
                if (patched != null) {
                    cur = patched
                    modified = true
                    matched.add("AppleThemeColors (${descToClassName(type)})")
                }
            }
            if (type == d.fontProviderClass && m.name != "<clinit>" && m.parameterTypes.isEmpty()) {
                val patched = hookFontProviderMethod(cur, d)
                if (patched != null) {
                    cur = patched
                    modified = true
                    if (matched.none { it.startsWith("CustomFontProvider") }) {
                        matched.add("CustomFontProvider (${descToClassName(type)})")
                    }
                }
            }
            if (type in d.edgePullClasses) {
                val patched = hookEdgeEffectPull(cur)
                if (patched != null) {
                    cur = patched
                    modified = true
                    if (matched.none { it.startsWith("LiquidOverscroll") }) {
                        matched.add("LiquidOverscroll (${descToClassName(type)})")
                    }
                }
            }
            if (type in d.mediaSessionCreateClasses) {
                val patched = hookMediaSessionCreate(cur)
                if (patched != null) {
                    cur = patched
                    modified = true
                    if (matched.none { it.startsWith("MediaSessionCover") }) {
                        matched.add("MediaSessionCover (${descToClassName(type)})")
                    }
                }
            }
            if (type == BOTTOM_TABS_CLS && m.parameterTypes.size == 1 && m.parameterTypes[0].toString() == "Ljava/util/List;") {
                val patched = hookBottomTabsUpdated(cur)
                if (patched != null) {
                    cur = patched
                    modified = true
                    if (matched.none { it.startsWith("LiquidGlassDock") }) {
                        matched.add("LiquidGlassDock")
                    }
                }
            }
            cur
        }

        val newVirtualMethods = cls.virtualMethods.map { m ->
            var cur = m
            when {
                type == "Lru/yandex/music/YMApplication;" && m.name == "onCreate" && m.parameterTypes.isEmpty() -> {
                    val patched = hookYMApplicationOnCreate(cur)
                    if (patched != null) {
                        cur = patched
                        modified = true
                        matched.add("YMApplication.onCreate")
                    }
                }
                type == "Lru/yandex/music/catalog/playlist/screen/PlaylistScreenActivity;" && m.name == "onCreate" -> {
                    val patched = hookPlaylistScreenActivity(cur)
                    if (patched != null) {
                        cur = patched
                        modified = true
                        matched.add("PlaylistScreenActivity (Donate + Settings)")
                    }
                }
                type == FRAGMENT_CLS && m.name == "onResume" && m.parameterTypes.isEmpty() && m.returnType == "V" -> {
                    val patched = hookFragmentOnResume(cur)
                    if (patched != null) {
                        cur = patched
                        modified = true
                        matched.add("FragmentTransitions")
                    }
                }
                type == RECYCLERVIEW_CLS && m.name == "dispatchOnScrolled" &&
                    m.parameterTypes.size == 2 && m.parameterTypes[0].toString() == "I" && m.parameterTypes[1].toString() == "I" -> {
                    val patched = hookRecyclerScrolled(cur)
                    if (patched != null) {
                        cur = patched
                        modified = true
                        matched.add("RecyclerScrollHaptics")
                    }
                }
                type == BOTTOM_TABS_CLS && m.parameterTypes.size == 1 && m.parameterTypes[0].toString() == "Ljava/util/List;" -> {
                    val patched = hookBottomTabsUpdated(cur)
                    if (patched != null) {
                        cur = patched
                        modified = true
                        if (matched.none { it.startsWith("LiquidGlassDock") }) {
                            matched.add("LiquidGlassDock")
                        }
                    }
                }
                type == d.audioTrackBuilderClass && m.name == d.audioTrackBuilderMethod -> {
                    val patched = hookAudioTrackBuilder(cur)
                    if (patched != null) {
                        cur = patched
                        modified = true
                        matched.add("HiResAudioTrack (${descToClassName(type)})")
                    }
                }
                type in d.equalizerClickClasses -> {
                    val patched = hookEqualizerClick(cur, d)
                    if (patched != null) {
                        cur = patched
                        modified = true
                        if (matched.none { it.startsWith("ProEqualizerClick") }) {
                            matched.add("ProEqualizerClick (${descToClassName(type)})")
                        }
                    }
                }
                type == d.composeScrollClass && m.parameterTypes.size == 1 && m.parameterTypes[0].toString() == "F" && m.returnType == "F" -> {
                    val patched = hookComposeScrollDelta(cur)
                    if (patched != null) {
                        cur = patched
                        modified = true
                        matched.add("ComposeScrollHaptics (${descToClassName(type)})")
                    }
                }
                type in d.mediaSessionCreateClasses -> {
                    val patched = hookMediaSessionCreate(cur)
                    if (patched != null) {
                        cur = patched
                        modified = true
                        if (matched.none { it.startsWith("MediaSessionCover") }) {
                            matched.add("MediaSessionCover (${descToClassName(type)})")
                        }
                    }
                }
                type in d.mediaSessionSetMetaClasses -> {
                    val patched = hookMediaSessionSetMetadata(cur)
                    if (patched != null) {
                        cur = patched
                        modified = true
                        if (matched.none { it.startsWith("MediaSessionMetadata") }) {
                            matched.add("MediaSessionMetadata (${descToClassName(type)})")
                        }
                    }
                }
                type == d.retryCheckFailClass -> {
                    val patched = hookRetryCheckFailFallback(cur, d)
                    if (patched != null) {
                        cur = patched
                        modified = true
                        if (matched.none { it.startsWith("DeletedTrackFallback") }) {
                            matched.add("DeletedTrackFallback (${descToClassName(type)})")
                        }
                    }
                }
                type == d.lyricsApiClass -> {
                    val patched = hookUncensoredLyrics(cur)
                    if (patched != null) {
                        cur = patched
                        modified = true
                        matched.add("UncensoredLyrics LRCLIB (${descToClassName(type)})")
                    }
                }
                type == d.appMetricaClass -> {
                    val patched = hookAppMetricaMethod(cur)
                    if (patched != null) {
                        cur = patched
                        modified = true
                        if (matched.none { it.startsWith("AppMetricaBlocker") }) {
                            matched.add("AppMetricaBlocker (${descToClassName(type)})")
                        }
                    }
                }
                type == d.collectionEmitClass && m.name == "emit" -> {
                    val patched = hookCollectionEmit(cur)
                    if (patched != null) {
                        cur = patched
                        modified = true
                        matched.add("CollectionVirtualPlaylists (${descToClassName(type)})")
                    }
                }
                type == d.playlistLoaderClass -> {
                    val p = m.parameterTypes
                    if (p.size == 3 && p[0].toString() == "Z" && p[1].toString() == "Z" && p[2].toString() == PLAYLIST_ID_ARG_CLS) {
                        val patched = hookPlaylistLoaderFlow(cur)
                        if (patched != null) {
                            cur = patched
                            modified = true
                            matched.add("LyudskoePlaylistLoader (${descToClassName(type)})")
                        }
                    }
                }
                type == d.likesCenterClass -> {
                    val patched = hookLikesCenterMethod(cur, d)
                    if (patched != null) {
                        cur = patched
                        modified = true
                        if (matched.none { it.startsWith("LocalLikes") }) {
                            matched.add("LocalLikes (${descToClassName(type)})")
                        }
                    }
                }
            }
            cur
        }

        if (!modified) {
            skipped.add(descToClassName(type))
            return null
        }

        return ImmutableClassDef(
            cls.type,
            cls.accessFlags,
            cls.superclass,
            cls.interfaces,
            cls.sourceFile,
            cls.annotations,
            newStaticFields,
            cls.instanceFields,
            newDirectMethods,
            newVirtualMethods
        )
    }

    // --- Individual Bytecode Hook Builders ---

    private fun invokeStatic1(reg: Int, methodRef: MethodReference): BuilderInstruction =
        if (reg <= 15) {
            BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, reg, 0, 0, 0, 0, methodRef)
        } else {
            BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, reg, 1, methodRef)
        }

    private fun invokeStatic2Consecutive(startReg: Int, methodRef: MethodReference): BuilderInstruction =
        if (startReg <= 14) {
            BuilderInstruction35c(Opcode.INVOKE_STATIC, 2, startReg, startReg + 1, 0, 0, 0, methodRef)
        } else {
            BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, startReg, 2, methodRef)
        }

    private fun hookYMApplicationOnCreate(m: Method): Method? {
        val origImpl = m.implementation ?: return null
        val mut = MutableMethodImplementation(origImpl)
        val p0 = mut.registerCount - 1
        val ref = ImmutableMethodReference(BRIDGE_CLS, "initApplication", listOf("Landroid/app/Application;"), "V")
        mut.addInstruction(0, invokeStatic1(p0, ref))
        return rebuildMethod(m, mut)
    }

    private fun hookAudioTrackBuilder(m: Method): Method? {
        if ((m.accessFlags and 0x8) != 0) return null
        if (m.returnType != "Landroid/media/AudioTrack;" || m.parameterTypes.size != 3) return null
        val origImpl = m.implementation ?: return null
        val totalParamRegs = 1 + countParamRegs(m.parameterTypes)
        if (origImpl.registerCount - totalParamRegs < 1) return null
        val p0 = origImpl.registerCount - totalParamRegs

        val mut = MutableMethodImplementation(origImpl)
        val fallbackLabel = mut.newLabelForIndex(0)
        val ref = ImmutableMethodReference(
            BRIDGE_CLS,
            "maybeBuildHiResAudioTrack",
            listOf("Ljava/lang/Object;", "Ljava/lang/Object;", "Ljava/lang/Object;", "I"),
            "Landroid/media/AudioTrack;"
        )
        mut.addInstruction(0, BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
        mut.addInstruction(0, BuilderInstruction21t(Opcode.IF_EQZ, 0, fallbackLabel))
        mut.addInstruction(0, BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, 0))
        if (p0 + 3 <= 15) {
            mut.addInstruction(0, BuilderInstruction35c(Opcode.INVOKE_STATIC, 4, p0, p0 + 1, p0 + 2, p0 + 3, 0, ref))
        } else {
            mut.addInstruction(0, BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, p0, 4, ref))
        }
        return rebuildMethod(m, mut)
    }

    private fun hookAudioProcessorChainCtor(m: Method, apArrayDesc: String): Method? {
        val origImpl = m.implementation ?: return null
        val p1 = origImpl.registerCount - 1
        val mut = MutableMethodImplementation(origImpl)
        val ref = ImmutableMethodReference(
            BRIDGE_CLS,
            "prependHiResProcessor",
            listOf("[Ljava/lang/Object;"),
            "[Ljava/lang/Object;"
        )
        mut.addInstruction(0, BuilderInstruction21c(Opcode.CHECK_CAST, p1, ImmutableTypeReference(apArrayDesc)))
        mut.addInstruction(0, BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, p1))
        mut.addInstruction(0, invokeStatic1(p1, ref))
        return rebuildMethod(m, mut)
    }

    private fun hookEqualizerClick(m: Method, d: Discovery): Method? {
        val origImpl = m.implementation ?: return null
        val hasEqStr = origImpl.instructions.any {
            (it.opcode == Opcode.CONST_STRING || it.opcode == Opcode.CONST_STRING_JUMBO) &&
                ((it as ReferenceInstruction).reference as StringReference).string ==
                "android.media.action.DISPLAY_AUDIO_EFFECT_CONTROL_PANEL"
        }
        if (!hasEqStr) return null
        val isStatic = (m.accessFlags and 0x8) != 0
        val totalParamRegs = (if (isStatic) 0 else 1) + countParamRegs(m.parameterTypes)
        if (origImpl.registerCount - totalParamRegs < 1) return null

        val ret = m.returnType
        if (ret != "V" && ret != "Ljava/lang/Object;" && ret != d.unitClass) return null

        val mut = MutableMethodImplementation(origImpl)
        val contLabel = mut.newLabelForIndex(0)
        val ref = ImmutableMethodReference(BRIDGE_CLS, "openRustEqIfAvailable", emptyList(), "Z")
        if (ret == "V") {
            mut.addInstruction(0, BuilderInstruction10x(Opcode.RETURN_VOID))
        } else {
            val unitFieldRef = com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference(
                d.unitClass, d.unitField, d.unitClass
            )
            mut.addInstruction(0, BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
            mut.addInstruction(0, BuilderInstruction21c(Opcode.SGET_OBJECT, 0, unitFieldRef))
        }
        mut.addInstruction(0, BuilderInstruction21t(Opcode.IF_EQZ, 0, contLabel))
        mut.addInstruction(0, BuilderInstruction11x(Opcode.MOVE_RESULT, 0))
        mut.addInstruction(0, BuilderInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0, ref))
        return rebuildMethod(m, mut)
    }

    private fun hookSettingsAbout(m: Method, d: Discovery): Method? {
        val rowCls = d.settingsRowClass ?: return null
        val clickName = d.settingsClickMethod ?: return null
        val origImpl = m.implementation ?: return null
        val mut = MutableMethodImplementation(origImpl)
        val insns = mut.instructions

        var lastClickIdx = -1
        var composerReg = -1
        for (i in insns.indices) {
            val ins = insns[i]
            if (ins.opcode == Opcode.INVOKE_STATIC_RANGE && ins is RegisterRangeInstruction && ins is ReferenceInstruction) {
                val mr = ins.reference as MethodReference
                if (mr.definingClass == rowCls && mr.name == clickName && mr.parameterTypes.size == 8) {
                    lastClickIdx = i
                    composerReg = ins.startRegister + 5 // 6th param is Composer
                }
            }
        }
        if (lastClickIdx < 0 || composerReg < 0) return null

        val ref = ImmutableMethodReference(BRIDGE_CLS, "renderSettingsSection", listOf("Ljava/lang/Object;"), "V")
        mut.addInstruction(lastClickIdx + 1, invokeStatic1(composerReg, ref))
        return rebuildMethod(m, mut)
    }

    private fun hookColorResource(m: Method): Method? {
        if (m.returnType != "J") return null
        val origImpl = m.implementation ?: return null
        val mut = MutableMethodImplementation(origImpl)
        val insns = mut.instructions
        val ref = ImmutableMethodReference(BRIDGE_CLS, "remapComposeColor", listOf("J"), "J")

        var inserted = 0
        for (i in insns.size - 1 downTo 0) {
            val ins = insns[i]
            if (ins.opcode == Opcode.RETURN_WIDE && ins is OneRegisterInstruction) {
                val r = ins.registerA
                mut.addInstruction(i, BuilderInstruction11x(Opcode.MOVE_RESULT_WIDE, r))
                mut.addInstruction(i, invokeStatic2Consecutive(r, ref))
                inserted++
            }
        }
        return if (inserted > 0) rebuildMethod(m, mut) else null
    }

    private fun hookFontProviderMethod(m: Method, d: Discovery): Method? {
        val tsCls = d.textStyleClass ?: return null
        val ffCls = d.fontFamilyClass ?: return null
        val origImpl = m.implementation ?: return null
        val mut = MutableMethodImplementation(origImpl)
        val insns = mut.instructions
        val ref = ImmutableMethodReference(BRIDGE_CLS, "resolveAppFont", listOf("Ljava/lang/Object;"), "Ljava/lang/Object;")

        var inserted = 0
        for (i in insns.size - 1 downTo 0) {
            val ins = insns[i]
            if (ins.opcode == Opcode.INVOKE_DIRECT_RANGE && ins is RegisterRangeInstruction && ins is ReferenceInstruction) {
                val mr = ins.reference as MethodReference
                if (mr.definingClass == tsCls && mr.name == "<init>" &&
                    mr.parameterTypes.size >= 10 && mr.parameterTypes[5].toString() == ffCls
                ) {
                    val fontReg = ins.startRegister + 1 + countParamRegs(mr.parameterTypes.subList(0, 5))
                    mut.addInstruction(i, BuilderInstruction21c(Opcode.CHECK_CAST, fontReg, ImmutableTypeReference(ffCls)))
                    mut.addInstruction(i, BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, fontReg))
                    mut.addInstruction(i, invokeStatic1(fontReg, ref))
                    inserted++
                }
            }
        }
        return if (inserted > 0) rebuildMethod(m, mut) else null
    }

    private fun hookComposeScrollDelta(m: Method): Method? {
        val origImpl = m.implementation ?: return null
        val mut = MutableMethodImplementation(origImpl)
        val insns = mut.instructions
        val ref = ImmutableMethodReference(LIQUID_CLS, "onRealScrollDelta", listOf("F"), "V")

        var inserted = 0
        for (i in insns.size - 1 downTo 0) {
            val ins = insns[i]
            if (ins.opcode == Opcode.RETURN && ins is OneRegisterInstruction) {
                mut.addInstruction(i, invokeStatic1(ins.registerA, ref))
                inserted++
            }
        }
        return if (inserted > 0) rebuildMethod(m, mut) else null
    }

    private fun hookEdgeEffectPull(m: Method): Method? {
        val p = m.parameterTypes
        if ((m.accessFlags and 0x8) == 0 || m.returnType != "F" || p.size != 3 ||
            p[0].toString() != "Landroid/widget/EdgeEffect;" || p[1].toString() != "F" || p[2].toString() != "F"
        ) return null
        val origImpl = m.implementation ?: return null
        val callsOnPull = origImpl.instructions.any { ins ->
            ins is ReferenceInstruction && ins.reference is MethodReference &&
                (ins.reference as MethodReference).let {
                    it.definingClass == "Landroid/widget/EdgeEffect;" && it.name == "onPullDistance"
                }
        }
        if (!callsOnPull) return null
        val deltaReg = origImpl.registerCount - 2 // p1 = deltaDistance
        val mut = MutableMethodImplementation(origImpl)
        val ref = ImmutableMethodReference(LIQUID_CLS, "onComposeEdgePull", listOf("F"), "V")
        mut.addInstruction(0, invokeStatic1(deltaReg, ref))
        return rebuildMethod(m, mut)
    }

    private fun hookMediaSessionCreate(m: Method): Method? {
        if (m.returnType != "Landroid/media/session/MediaSession;") return null
        val origImpl = m.implementation ?: return null
        val callsInit = origImpl.instructions.any { ins ->
            ins is ReferenceInstruction && ins.reference is MethodReference &&
                (ins.reference as MethodReference).let {
                    it.definingClass == "Landroid/media/session/MediaSession;" && it.name == "<init>"
                }
        }
        if (!callsInit) return null
        val mut = MutableMethodImplementation(origImpl)
        val insns = mut.instructions
        val ref = ImmutableMethodReference(BRIDGE_CLS, "onMediaSessionCreated", listOf("Landroid/media/session/MediaSession;"), "V")
        var inserted = 0
        for (i in insns.size - 1 downTo 0) {
            val ins = insns[i]
            if (ins.opcode == Opcode.RETURN_OBJECT && ins is OneRegisterInstruction) {
                mut.addInstruction(i, invokeStatic1(ins.registerA, ref))
                inserted++
            }
        }
        return if (inserted > 0) rebuildMethod(m, mut) else null
    }

    private fun hookMediaSessionSetMetadata(m: Method): Method? {
        if (m.returnType != "V" || m.parameterTypes.size != 1 || !m.parameterTypes[0].toString().contains("MediaMetadata")) return null
        val origImpl = m.implementation ?: return null
        val callsSet = origImpl.instructions.any { ins ->
            ins is ReferenceInstruction && ins.reference is MethodReference &&
                (ins.reference as MethodReference).let {
                    it.definingClass == "Landroid/media/session/MediaSession;" && it.name == "setMetadata"
                }
        }
        if (!callsSet) return null
        val p1 = origImpl.registerCount - 1
        val mut = MutableMethodImplementation(origImpl)
        val ref = ImmutableMethodReference(BRIDGE_CLS, "onMediaMetadataCompatUpdated", listOf("Ljava/lang/Object;"), "V")
        mut.addInstruction(0, invokeStatic1(p1, ref))
        return rebuildMethod(m, mut)
    }

    private fun hookFragmentOnResume(m: Method): Method? {
        val origImpl = m.implementation ?: return null
        val p0 = origImpl.registerCount - 1
        val mut = MutableMethodImplementation(origImpl)
        val ref = ImmutableMethodReference(LIQUID_CLS, "onFragmentResumed", listOf("Ljava/lang/Object;"), "V")
        mut.addInstruction(0, invokeStatic1(p0, ref))
        return rebuildMethod(m, mut)
    }

    private fun hookRecyclerScrolled(m: Method): Method? {
        val origImpl = m.implementation ?: return null
        val p1 = origImpl.registerCount - 2
        val mut = MutableMethodImplementation(origImpl)
        val ref = ImmutableMethodReference(LIQUID_CLS, "onRealScrollDeltaXY", listOf("I", "I"), "V")
        mut.addInstruction(0, invokeStatic2Consecutive(p1, ref))
        return rebuildMethod(m, mut)
    }

    private fun hookBottomTabsUpdated(m: Method): Method? {
        if ((m.accessFlags and 0x8) != 0) return null
        val origImpl = m.implementation ?: return null
        val p0 = origImpl.registerCount - 2
        val mut = MutableMethodImplementation(origImpl)
        val ref = ImmutableMethodReference(LIQUID_CLS, "onBottomTabsUpdated", listOf("Landroid/view/View;", "Ljava/util/List;"), "V")
        mut.addInstruction(0, invokeStatic2Consecutive(p0, ref))
        return rebuildMethod(m, mut)
    }

    private fun hookTrackDownloadDataCtor(m: Method): Method? {
        val origImpl = m.implementation ?: return null
        val mut = MutableMethodImplementation(origImpl)
        val paramRegCount = 1 + countParamRegs(m.parameterTypes)
        val p0 = mut.registerCount - paramRegCount
        val ref = ImmutableMethodReference(BRIDGE_CLS, "onTrackDownloadDataCreated", listOf("Ljava/lang/Object;"), "V")

        val insns = mut.instructions
        var inserted = 0
        for (i in insns.size - 1 downTo 0) {
            if (insns[i].opcode == Opcode.RETURN_VOID) {
                mut.addInstruction(i, invokeStatic1(p0, ref))
                inserted++
            }
        }
        return if (inserted > 0) rebuildMethod(m, mut) else null
    }

    private fun hookRetryCheckFailFallback(m: Method, d: Discovery): Method? {
        if (!m.returnType.startsWith("L")) return null
        val origImpl = m.implementation ?: return null
        val trackType = d.trackIdType ?: return null
        val qualType = d.qualityType ?: return null
        val mut = MutableMethodImplementation(origImpl)
        val insns = mut.instructions

        // Match: invoke-direct {vEx, vCode}, <Ex>-><init>(I)V immediately followed by throw vEx
        // (R8 often hoists new-instance vEx above invoke-virtual ->c()I, so we recreate new-instance on fallback!)
        data class ThrowSite(val invokeIdx: Int, val exReg: Int, val codeReg: Int, val exType: String)
        val sites = mutableListOf<ThrowSite>()
        for (i in 0 until insns.size - 1) {
            val b = insns[i]
            val c = insns[i + 1]
            if (b.opcode == Opcode.INVOKE_DIRECT && c.opcode == Opcode.THROW) {
                val mr = (b as ReferenceInstruction).reference as MethodReference
                val bRegs = b as FiveRegisterInstruction
                val cReg = (c as OneRegisterInstruction).registerA
                if (mr.name == "<init>" &&
                    mr.parameterTypes.size == 1 &&
                    mr.parameterTypes[0].toString() == "I" &&
                    bRegs.registerCount == 2 &&
                    bRegs.registerC == cReg
                ) {
                    sites.add(ThrowSite(i, cReg, bRegs.registerD, mr.definingClass))
                }
            }
        }
        if (sites.isEmpty()) return null

        // Discover track & quality registers via the LAST iget-object / check-cast before the first throw site
        val firstSiteIdx = sites.first().invokeIdx
        var trackReg = -1
        var qualReg = -1
        for (i in 0 until firstSiteIdx) {
            val ins = insns[i]
            if (ins.opcode == Opcode.CHECK_CAST && ins is OneRegisterInstruction && ins is ReferenceInstruction) {
                val t = (ins.reference as TypeReference).type
                if (t == trackType) trackReg = ins.registerA
                else if (t == qualType) qualReg = ins.registerA
            } else if (ins.opcode == Opcode.IGET_OBJECT && ins is TwoRegisterInstruction && ins is ReferenceInstruction) {
                val fr = ins.reference as FieldReference
                if (fr.type == trackType) trackReg = ins.registerA
                else if (fr.type == qualType) qualReg = ins.registerA
            }
        }
        if (trackReg !in 0..15 || qualReg !in 0..15) return null

        val ref = ImmutableMethodReference(
            BRIDGE_CLS,
            "maybeBuildFallbackFileInfo",
            listOf("Ljava/lang/Object;", "Ljava/lang/Object;", "I"),
            "Ljava/lang/Object;"
        )

        var applied = 0
        for (site in sites.asReversed()) {
            if (site.codeReg !in 0..15 || site.exReg !in 0..15) continue
            val idx = site.invokeIdx
            // Insert recreate new-instance at idx so the label targets new-instance -> invoke-direct -> throw!
            mut.addInstruction(idx, BuilderInstruction21c(Opcode.NEW_INSTANCE, site.exReg, ImmutableTypeReference(site.exType)))
            val recreateLabel = mut.newLabelForIndex(idx)
            mut.addInstruction(idx, BuilderInstruction11x(Opcode.RETURN_OBJECT, site.exReg))
            if (m.returnType != "Ljava/lang/Object;") {
                mut.addInstruction(idx, BuilderInstruction21c(Opcode.CHECK_CAST, site.exReg, ImmutableTypeReference(m.returnType)))
            }
            mut.addInstruction(idx, BuilderInstruction21t(Opcode.IF_EQZ, site.exReg, recreateLabel))
            mut.addInstruction(idx, BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, site.exReg))
            mut.addInstruction(
                idx,
                BuilderInstruction35c(Opcode.INVOKE_STATIC, 3, trackReg, qualReg, site.codeReg, 0, 0, ref)
            )
            applied++
        }
        return if (applied > 0) rebuildMethod(m, mut) else null
    }

    private fun hookUncensoredLyrics(m: Method): Method? {
        if (!m.returnType.startsWith("L")) return null
        val origImpl = m.implementation ?: return null
        val params = m.parameterTypes
        if (params.size < 3 || params[0].toString() != "Ljava/lang/String;") return null

        val mut = MutableMethodImplementation(origImpl)
        val insns = mut.instructions
        val hasSecret = insns.any {
            (it.opcode == Opcode.CONST_STRING || it.opcode == Opcode.CONST_STRING_JUMBO) &&
                ((it as ReferenceInstruction).reference as StringReference).string == "p93jhgh689SBReK6ghtw62"
        }
        if (!hasSecret) return null

        // Find currentTimeMillis() call, then walk backwards to the nearest ResultKt.throwOnFailure (invoke-static (Object)V)
        val clockIdx = insns.indexOfFirst {
            (it.opcode == Opcode.INVOKE_INTERFACE || it.opcode == Opcode.INVOKE_VIRTUAL) &&
                ((it as ReferenceInstruction).reference as MethodReference).name == "currentTimeMillis"
        }
        if (clockIdx <= 2) return null

        var injectIdx = -1
        for (i in (clockIdx - 1) downTo maxOf(0, clockIdx - 12)) {
            val ins = insns[i]
            if (ins.opcode == Opcode.INVOKE_STATIC) {
                val mr = (ins as ReferenceInstruction).reference as MethodReference
                if (mr.parameterTypes.size == 1 && mr.parameterTypes[0].toString() == "Ljava/lang/Object;" && mr.returnType == "V") {
                    injectIdx = i + 1
                    break
                }
            }
        }
        if (injectIdx < 0) return null

        // Parameter registers: p0=this, p1=trackId (String), p2=format (Enum), p3=continuation
        val totalParamRegs = 1 + countParamRegs(params)
        val p1 = mut.registerCount - totalParamRegs + 1
        val p2 = p1 + 1
        val tmpReg = if (mut.registerCount - totalParamRegs >= 2) 1 else 0

        // Copy p1/p2 into low regs if > 15? Check first:
        val ref = ImmutableMethodReference(
            BRIDGE_CLS,
            "maybeFetchUncensoredLyrics",
            listOf("Ljava/lang/String;", "Ljava/lang/Object;"),
            "Ljava/lang/Object;"
        )
        if (p1 <= 15 && p2 <= 15) {
            val fallbackLabel = mut.newLabelForIndex(injectIdx)
            mut.addInstruction(injectIdx, BuilderInstruction11x(Opcode.RETURN_OBJECT, tmpReg))
            if (m.returnType != "Ljava/lang/Object;") {
                mut.addInstruction(injectIdx, BuilderInstruction21c(Opcode.CHECK_CAST, tmpReg, ImmutableTypeReference(m.returnType)))
            }
            mut.addInstruction(injectIdx, BuilderInstruction21t(Opcode.IF_EQZ, tmpReg, fallbackLabel))
            mut.addInstruction(injectIdx, BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, tmpReg))
            mut.addInstruction(injectIdx, BuilderInstruction35c(Opcode.INVOKE_STATIC, 2, p1, p2, 0, 0, 0, ref))
            return rebuildMethod(m, mut)
        } else if (mut.registerCount - totalParamRegs >= 2) {
            // Use invoke-static/range {p1, p2} since p1 and p2 are consecutive!
            val fallbackLabel = mut.newLabelForIndex(injectIdx)
            mut.addInstruction(injectIdx, BuilderInstruction11x(Opcode.RETURN_OBJECT, tmpReg))
            if (m.returnType != "Ljava/lang/Object;") {
                mut.addInstruction(injectIdx, BuilderInstruction21c(Opcode.CHECK_CAST, tmpReg, ImmutableTypeReference(m.returnType)))
            }
            mut.addInstruction(injectIdx, BuilderInstruction21t(Opcode.IF_EQZ, tmpReg, fallbackLabel))
            mut.addInstruction(injectIdx, BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, tmpReg))
            mut.addInstruction(injectIdx, BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, p1, 2, ref))
            return rebuildMethod(m, mut)
        }
        return null
    }

    private fun hookAppMetricaMethod(m: Method): Method? {
        if (m.returnType != "V") return null
        val p = m.parameterTypes.map { it.toString() }
        // Only block event reporting methods; NEVER block activate() / void () / void (Z) which
        // can leave AppMetrica/Passport uninitialized and crash on older 2024.x builds!
        val shouldBlock = when (p) {
            listOf("Ljava/lang/String;", "Ljava/util/Map;"),
            listOf("Ljava/lang/String;", "Ljava/lang/String;") -> true
            else -> false
        }
        if (!shouldBlock) return null
        val origImpl = m.implementation ?: return null
        val localCount = origImpl.registerCount - (1 + countParamRegs(m.parameterTypes))
        if (localCount < 1) return null

        val mut = MutableMethodImplementation(origImpl)
        val contLabel = mut.newLabelForIndex(0)
        val ref = ImmutableMethodReference(MANAGER_CLS, "isMetricaDisabled", emptyList(), "Z")
        mut.addInstruction(0, BuilderInstruction10x(Opcode.RETURN_VOID))
        mut.addInstruction(0, BuilderInstruction21t(Opcode.IF_EQZ, 0, contLabel))
        mut.addInstruction(0, BuilderInstruction11x(Opcode.MOVE_RESULT, 0))
        mut.addInstruction(0, BuilderInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0, ref))
        return rebuildMethod(m, mut)
    }

    private fun hookPlaylistScreenActivity(m: Method): Method? {
        val origImpl = m.implementation ?: return null
        val mut = MutableMethodImplementation(origImpl)
        val insns = mut.instructions

        // Find: check-cast vArg, PlaylistIdArg; followed by optional iput-object vArg, p0, ...
        val castIdx = insns.indexOfFirst {
            it.opcode == Opcode.CHECK_CAST &&
                ((it as ReferenceInstruction).reference as TypeReference).type == PLAYLIST_ID_ARG_CLS
        }
        if (castIdx < 0) return null
        val argReg = (insns[castIdx] as OneRegisterInstruction).registerA
        var injectIdx = castIdx + 1
        if (injectIdx < insns.size && insns[injectIdx].opcode == Opcode.IPUT_OBJECT) {
            injectIdx++
        }

        val p0 = mut.registerCount - (1 + countParamRegs(m.parameterTypes))
        if (p0 > 15 || argReg > 15) return null

        val ref = ImmutableMethodReference(
            BRIDGE_CLS,
            "maybeHandleDonateOrSettings",
            listOf("Landroid/app/Activity;", "Ljava/lang/Object;"),
            "Z"
        )
        val contLabel = mut.newLabelForIndex(injectIdx)
        // Use v1 if available and != argReg, else argReg (it's already stored in field)
        val resReg = if (argReg != 1 && (mut.registerCount - (1 + countParamRegs(m.parameterTypes))) >= 2) 1 else argReg
        mut.addInstruction(injectIdx, BuilderInstruction10x(Opcode.RETURN_VOID))
        mut.addInstruction(injectIdx, BuilderInstruction21t(Opcode.IF_EQZ, resReg, contLabel))
        mut.addInstruction(injectIdx, BuilderInstruction11x(Opcode.MOVE_RESULT, resReg))
        mut.addInstruction(injectIdx, BuilderInstruction35c(Opcode.INVOKE_STATIC, 2, p0, argReg, 0, 0, 0, ref))
        return rebuildMethod(m, mut)
    }

    private fun hookCollectionEmit(m: Method): Method? {
        val origImpl = m.implementation ?: return null
        val mut = MutableMethodImplementation(origImpl)
        val insns = mut.instructions

        // Find: iget-object vList, ..., ...->a:Ljava/util/List; followed within 5 instructions by invoke-interface {vList}, Ljava/util/List;->isEmpty()Z
        for (i in 0 until insns.size - 1) {
            val ins = insns[i]
            if (ins.opcode == Opcode.IGET_OBJECT && ins is TwoRegisterInstruction && ins is ReferenceInstruction) {
                val fr = ins.reference as FieldReference
                if (fr.type == "Ljava/util/List;" && fr.name == "a") {
                    val listReg = ins.registerA
                    val hasIsEmpty = (i + 1 until minOf(insns.size, i + 7)).any { j ->
                        val next = insns[j]
                        next.opcode == Opcode.INVOKE_INTERFACE &&
                            ((next as ReferenceInstruction).reference as MethodReference).let {
                                it.definingClass == "Ljava/util/List;" && it.name == "isEmpty"
                            } &&
                            (next as FiveRegisterInstruction).registerC == listReg
                    }
                    if (hasIsEmpty) {
                        val ref = ImmutableMethodReference(BRIDGE_CLS, "prependUncensoredPlaylist", listOf("Ljava/util/List;"), "Ljava/util/List;")
                        mut.addInstruction(i + 1, BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, listReg))
                        mut.addInstruction(i + 1, invokeStatic1(listReg, ref))
                        return rebuildMethod(m, mut)
                    }
                }
            }
        }
        return null
    }

    private fun hookPlaylistLoaderFlow(m: Method): Method? {
        val origImpl = m.implementation ?: return null
        val totalParamRegs = 1 + countParamRegs(m.parameterTypes)
        if (origImpl.registerCount - totalParamRegs < 1) return null
        val p3 = origImpl.registerCount - 1 // 3rd arg (PlaylistIdArg)

        val mut = MutableMethodImplementation(origImpl)
        val contLabel = mut.newLabelForIndex(0)
        val ref = ImmutableMethodReference(BRIDGE_CLS, "maybeGetUncensoredPlaylistFlow", listOf("Ljava/lang/Object;"), "Ljava/lang/Object;")
        val retType = ImmutableTypeReference(m.returnType)

        mut.addInstruction(0, BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
        mut.addInstruction(0, BuilderInstruction21c(Opcode.CHECK_CAST, 0, retType))
        mut.addInstruction(0, BuilderInstruction21t(Opcode.IF_EQZ, 0, contLabel))
        mut.addInstruction(0, BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, 0))
        mut.addInstruction(0, invokeStatic1(p3, ref))
        return rebuildMethod(m, mut)
    }

    private fun hookMergeLocalLikes(m: Method): Method? {
        val origImpl = m.implementation ?: return null
        val p0 = origImpl.registerCount - 1 // static method, 1 param
        val fullType = ImmutableTypeReference(m.parameterTypes[0].toString())
        val mut = MutableMethodImplementation(origImpl)
        val ref = ImmutableMethodReference(BRIDGE_CLS, "maybeMergeLocalLikesIntoLikedPlaylist", listOf("Ljava/lang/Object;"), "Ljava/lang/Object;")

        mut.addInstruction(0, BuilderInstruction21c(Opcode.CHECK_CAST, p0, fullType))
        mut.addInstruction(0, BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, p0))
        mut.addInstruction(0, invokeStatic1(p0, ref))
        return rebuildMethod(m, mut)
    }

    private fun hookLikesCenterMethod(m: Method, d: Discovery): Method? {
        val origImpl = m.implementation ?: return null
        val p = m.parameterTypes.map { it.toString() }
        val totalParamRegs = 1 + countParamRegs(m.parameterTypes)
        val localCount = origImpl.registerCount - totalParamRegs

        // l(HashMap, Continuation) -> onLikesMapUpdate(HashMap)
        if (p.size == 2 && p[0] == "Ljava/util/HashMap;") {
            val p1 = origImpl.registerCount - totalParamRegs + 1
            val mut = MutableMethodImplementation(origImpl)
            val ref = ImmutableMethodReference(BRIDGE_CLS, "onLikesMapUpdate", listOf("Ljava/util/HashMap;"), "V")
            mut.addInstruction(0, invokeStatic1(p1, ref))
            return rebuildMethod(m, mut)
        }

        // Track or CompositeTrackId like handler (strictly require Object return type to prevent VerifyError!)
        if (m.returnType == "Ljava/lang/Object;" &&
            p.size == 4 &&
            (p[0] == TRACK_CLS || p[0] == COMPOSITE_TRACK_ID_CLS) &&
            p[2] == "J" &&
            localCount >= 1
        ) {
            val p1 = origImpl.registerCount - totalParamRegs + 1
            val p2 = p1 + 1
            val methodName = if (p[0] == TRACK_CLS) "maybeHandleLocalLikeTrack" else "maybeHandleLocalLikeComposite"
            val ref = ImmutableMethodReference(BRIDGE_CLS, methodName, listOf("Ljava/lang/Object;", "Ljava/lang/Object;"), "Z")
            val unitFieldRef = com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference(d.unitClass, d.unitField, d.unitClass)

            val mut = MutableMethodImplementation(origImpl)
            val contLabel = mut.newLabelForIndex(0)
            mut.addInstruction(0, BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
            mut.addInstruction(0, BuilderInstruction21c(Opcode.SGET_OBJECT, 0, unitFieldRef))
            mut.addInstruction(0, BuilderInstruction21t(Opcode.IF_EQZ, 0, contLabel))
            mut.addInstruction(0, BuilderInstruction11x(Opcode.MOVE_RESULT, 0))
            if (p1 <= 15 && p2 <= 15) {
                mut.addInstruction(0, BuilderInstruction35c(Opcode.INVOKE_STATIC, 2, p1, p2, 0, 0, 0, ref))
            } else {
                mut.addInstruction(0, BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, p1, 2, ref))
            }
            return rebuildMethod(m, mut)
        }
        return null
    }

    private fun hookFallbackItemTrack(m: Method): Method? {
        val origImpl = m.implementation ?: return null
        val mut = MutableMethodImplementation(origImpl)
        val insns = mut.instructions

        val hasFallbackStr = insns.any {
            (it.opcode == Opcode.CONST_STRING || it.opcode == Opcode.CONST_STRING_JUMBO) &&
                ((it as ReferenceInstruction).reference as StringReference).string.startsWith("[connect][key-not-found] FallbackItem(playableId=")
        }
        if (!hasFallbackStr) return null

        for (i in insns.indices) {
            val ins = insns[i]
            if (ins.opcode == Opcode.INVOKE_DIRECT_RANGE && ins is RegisterRangeInstruction && ins is ReferenceInstruction) {
                val mr = ins.reference as MethodReference
                if (mr.definingClass == TRACK_CLS && mr.name == "<init>") {
                    val trackReg = ins.startRegister
                    val ref = ImmutableMethodReference(BRIDGE_CLS, "maybeEnrichTrack", listOf("Ljava/lang/Object;"), "Ljava/lang/Object;")
                    mut.addInstruction(i + 1, BuilderInstruction21c(Opcode.CHECK_CAST, trackReg, ImmutableTypeReference(TRACK_CLS)))
                    mut.addInstruction(i + 1, BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, trackReg))
                    mut.addInstruction(i + 1, invokeStatic1(trackReg, ref))
                    return rebuildMethod(m, mut)
                }
            }
        }
        return null
    }

    private fun replaceStringLiteral(m: Method, oldStr: String, newStr: String): Method? {
        val origImpl = m.implementation ?: return null
        val mut = MutableMethodImplementation(origImpl)
        val insns = mut.instructions
        var changed = false
        for (i in insns.indices) {
            val ins = insns[i]
            if ((ins.opcode == Opcode.CONST_STRING || ins.opcode == Opcode.CONST_STRING_JUMBO) &&
                ins is OneRegisterInstruction && ins is ReferenceInstruction
            ) {
                val s = (ins.reference as StringReference).string
                if (s == oldStr) {
                    mut.replaceInstruction(i, BuilderInstruction21c(Opcode.CONST_STRING, ins.registerA, ImmutableStringReference(newStr)))
                    changed = true
                }
            }
        }
        return if (changed) rebuildMethod(m, mut) else null
    }

    private fun countParamRegs(params: List<CharSequence>): Int {
        var total = 0
        for (p in params) {
            val s = p.toString()
            total += if (s == "J" || s == "D") 2 else 1
        }
        return total
    }

    private fun rebuildMethod(m: Method, impl: MutableMethodImplementation): Method =
        ImmutableMethod(
            m.definingClass,
            m.name,
            m.parameters,
            m.returnType,
            m.accessFlags,
            m.annotations,
            m.hiddenApiRestrictions,
            impl
        )

    private fun descToClassName(desc: String): String =
        desc.removePrefix("L").removeSuffix(";").replace('/', '.')
}
