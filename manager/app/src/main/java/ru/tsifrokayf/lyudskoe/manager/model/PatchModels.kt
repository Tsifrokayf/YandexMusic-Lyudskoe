package ru.tsifrokayf.lyudskoe.manager.model

import java.io.File

enum class InstalledStatus {
    NOT_INSTALLED,
    OFFICIAL_COMPATIBLE,
    OFFICIAL_ANY_VERSION,
    PATCHED_BY_MANAGER,
    PATCHED_OTHER
}

data class InstalledMusicInfo(
    val status: InstalledStatus,
    val versionName: String? = null,
    val versionCode: Long = 0L,
    val baseApkPath: String? = null,
    val splitApkPaths: List<String> = emptyList(),
    val baseSha256: String? = null,
    val certSha256: String? = null,
    val isLyudskoeMod: Boolean = false,
    val embeddedPatchRevision: String? = null
)

data class RemoteReleaseInfo(
    val tagName: String,
    val releaseName: String,
    val assetName: String,
    val downloadUrl: String,
    val assetSizeBytes: Long,
    val assetUpdatedAt: String,
    val patchRevision: String,
    val changelog: String,
    val managerApkName: String? = null,
    val managerApkUrl: String? = null,
    val managerApkSizeBytes: Long = 0L,
    val remoteManagerVersionCode: Int = 0,
    val remoteManagerVersionName: String? = null
)

data class DeltaEntry(
    val entry: String,
    val delta: String,
    val origSha256: String,
    val origSize: Int,
    val targetSha256: String,
    val targetSize: Int,
    val store: Boolean
)

data class AddEntry(
    val entry: String,
    val source: String,
    val sha256: String,
    val size: Int,
    val store: Boolean
)

data class PatchManifest(
    val formatVersion: Int,
    val name: String,
    val author: String,
    val targetPackage: String,
    val targetVersionName: String,
    val targetVersionCode: Long,
    val baseApkSha256: String,
    val zstdWindowLog: Int,
    val donateUrl: String,
    val changelog: String,
    val deltas: List<DeltaEntry>,
    val adds: List<AddEntry>
)

enum class StepState {
    PENDING,
    RUNNING,
    DONE,
    ERROR
}

data class PatchStep(
    val id: String,
    val title: String,
    val state: StepState = StepState.PENDING,
    val detail: String = ""
)

data class PreparedInstallSet(
    val signedApks: List<File>,
    val needsUninstallFirst: Boolean
)
