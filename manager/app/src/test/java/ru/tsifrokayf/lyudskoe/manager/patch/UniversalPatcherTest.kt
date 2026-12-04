package ru.tsifrokayf.lyudskoe.manager.patch

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

class UniversalPatcherTest {

    @Test
    fun testUniversalPatchOnOfficialBaseApkIfPresent() {
        val officialBase = File(
            "/Users/tsifrokayf/.gemini/antigravity/brain/c8a1d35d-da01-49f7-bcfc-fc6c6acac7ac/scratch/official_base.apk"
        )
        if (!officialBase.exists()) {
            // Skip in CI where proprietary official_base.apk is not present
            return
        }

        val assetsRoot = File("src/main/assets/universal")
        val densities = listOf("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")
        val mipmaps = LinkedHashMap<String, ByteArray>()
        for (d in densities) {
            mipmaps[d] = File(assetsRoot, "icons/ic_launcher_$d.webp").readBytes()
            mipmaps["${d}_round"] = File(assetsRoot, "icons/ic_launcher_round_$d.webp").readBytes()
        }

        val bundleNames = listOf(
            "uncensored_db.tsv",
            "uncensored_tracks.tsv",
            "uncensored_removed.txt",
            "cover_lyudskoe.jpg",
            "cover_shaurma.jpg"
        )
        val assetsMap = bundleNames.associateWith { File(assetsRoot, it).readBytes() }

        val uniAssets = UniversalYandexPatcher.UniversalAssets(
            runtimeDex = File(assetsRoot, "lyudskoe_runtime.dex").readBytes(),
            assetsToBundle = assetsMap,
            launcherFgPng = File(assetsRoot, "icons/ic_launcher_foreground.png").readBytes(),
            mipmapWebps = mipmaps
        )

        val outApk = File("/tmp/lyudskoe_universal_test_out.apk")
        outApk.delete()

        val t0 = System.currentTimeMillis()
        val report = UniversalYandexPatcher.patchAnyBaseApk(officialBase, outApk, uniAssets) { msg ->
            println("[UNI] $msg")
        }
        val elapsed = System.currentTimeMillis() - t0

        println("=== UNIVERSAL PATCH REPORT (${elapsed}ms) ===")
        println("MATCHED (${report.matchedHooks.size}):")
        report.matchedHooks.forEach { println("  + $it") }
        println("SKIPPED (${report.skippedHooks.size}):")
        report.skippedHooks.forEach { println("  - $it") }
        println("CONFIG PROPS:")
        report.configProps.stringPropertyNames().sorted().forEach { k ->
            println("  $k = ${report.configProps.getProperty(k)}")
        }

        assertTrue("TrackDownloadData must match", report.matchedHooks.any { it.startsWith("TrackDownloadData") })
        assertTrue("YMApplication must match", report.matchedHooks.contains("YMApplication.onCreate"))
        assertTrue("DeletedTrackFallback must match", report.matchedHooks.any { it.startsWith("DeletedTrackFallback") })
        assertTrue("UncensoredLyrics must match", report.matchedHooks.any { it.startsWith("UncensoredLyrics") })
        assertTrue("AppMetricaBlocker must match", report.matchedHooks.any { it.startsWith("AppMetricaBlocker") })
        assertTrue("PlaylistScreenActivity must match", report.matchedHooks.any { it.startsWith("PlaylistScreenActivity") })
        assertTrue("CollectionVirtualPlaylists must match", report.matchedHooks.any { it.startsWith("CollectionVirtualPlaylists") })
        assertTrue("LyudskoePlaylistLoader must match", report.matchedHooks.any { it.startsWith("LyudskoePlaylistLoader") })
        assertTrue("LocalLikes must match", report.matchedHooks.any { it.startsWith("LocalLikes ") })
        assertTrue("FallbackItemRestore must match", report.matchedHooks.any { it.startsWith("FallbackItemRestore") })
        assertTrue("PassportAccountType must match", report.matchedHooks.contains("PassportAccountType"))

        ZipFile(outApk).use { zf ->
            assertTrue("classes8.dex injected", zf.getEntry("classes8.dex") != null)
            assertTrue("universal props injected", zf.getEntry("assets/lyudskoe_universal.properties") != null)
            assertTrue("launcher fg png injected", zf.getEntry("res/drawable/ic_launcher_foreground.png") != null)
        }
    }
}
