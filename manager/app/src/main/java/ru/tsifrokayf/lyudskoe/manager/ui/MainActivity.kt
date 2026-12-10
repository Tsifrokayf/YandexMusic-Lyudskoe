package ru.tsifrokayf.lyudskoe.manager.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import ru.tsifrokayf.lyudskoe.manager.BuildConfig
import ru.tsifrokayf.lyudskoe.manager.apk.InstallEvent
import ru.tsifrokayf.lyudskoe.manager.apk.InstallEventBus
import ru.tsifrokayf.lyudskoe.manager.apk.PackageDetector
import ru.tsifrokayf.lyudskoe.manager.apk.SessionInstaller
import ru.tsifrokayf.lyudskoe.manager.crypto.LocalKeystoreManager
import ru.tsifrokayf.lyudskoe.manager.model.InstalledMusicInfo
import ru.tsifrokayf.lyudskoe.manager.model.InstalledStatus
import ru.tsifrokayf.lyudskoe.manager.model.PatchStep
import ru.tsifrokayf.lyudskoe.manager.model.PreparedInstallSet
import ru.tsifrokayf.lyudskoe.manager.model.RemoteReleaseInfo
import ru.tsifrokayf.lyudskoe.manager.model.StepState
import ru.tsifrokayf.lyudskoe.manager.patch.LyudskoePatcher
import ru.tsifrokayf.lyudskoe.manager.patch.PatchRepository
import java.io.File
import java.io.FileOutputStream

data class ManagerUiState(
    val installed: InstalledMusicInfo = InstalledMusicInfo(InstalledStatus.NOT_INSTALLED),
    val release: RemoteReleaseInfo? = null,
    val releaseLoading: Boolean = true,
    val releaseError: String? = null,
    val installedPatchRevision: String? = null,
    val hasCachedOfficialBackup: Boolean = false,
    val safeModeUniversal: Boolean = false,
    val isUpdatingManager: Boolean = false,
    val managerUpdateProgress: String? = null,
    val localLyudFile: File? = null,
    val isPatching: Boolean = false,
    val steps: List<PatchStep> = emptyList(),
    val errorMessage: String? = null,
    val successMessage: String? = null,
    val pendingInstallSet: PreparedInstallSet? = null,
    val showUninstallDialog: Boolean = false,
    val showManagerUpdateDialog: Boolean = false,
    val showPatchUpdateDialog: Boolean = false
) {
    val hasManagerUpdate: Boolean
        get() = release != null &&
            release.managerApkUrl != null &&
            (release.remoteManagerVersionCode > BuildConfig.VERSION_CODE ||
                PatchRepository.compareSemVer(release.remoteManagerVersionName, BuildConfig.VERSION_NAME) > 0)

    val effectiveAvailablePatchRevision: String
        get() {
            val remote = release?.patchRevision.orEmpty()
            val bundled = PatchRepository.BUNDLED_PATCH_REVISION
            return if (remote.isNotBlank() && PatchRepository.comparePatchRevision(remote, bundled) > 0) {
                remote
            } else {
                bundled
            }
        }

    val hasPatchUpdate: Boolean
        get() {
            val targetRev = effectiveAvailablePatchRevision
            if (targetRev.isBlank()) return false
            val isInstalledMod = installed.status == InstalledStatus.PATCHED_BY_MANAGER ||
                (installed.status == InstalledStatus.PATCHED_OTHER && installed.isLyudskoeMod)
            if (!isInstalledMod) return false
            val cur = installedPatchRevision
            return cur.isNullOrBlank() || PatchRepository.comparePatchRevision(targetRev, cur) > 0
        }
}

class MainActivity : ComponentActivity() {

    private lateinit var keystoreManager: LocalKeystoreManager
    private lateinit var detector: PackageDetector
    private lateinit var repository: PatchRepository
    private lateinit var patcher: LyudskoePatcher
    private lateinit var installer: SessionInstaller

    private val uiState = mutableStateOf(ManagerUiState())
    private var pendingPatchRevisionToSave: String? = null
    private var activeInstallIsSelfUpdate: Boolean = false
    private var lastAutoCheckMs: Long = 0L
    private var autoUpdateDialogShownOnce: Boolean = false
    private var autoPatchDialogShownOnce: Boolean = false

    private val pickApkLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = uri.lastPathSegment ?: "yandex_music.apks"
            startPatchFlow(LyudskoePatcher.SourceInput.UserSelectedFile(uri, name))
        }
    }

    private val pickLyudLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            lifecycleScope.launch {
                runCatching {
                    val dst = File(filesDir, "patches/custom_local.lyud").apply { parentFile?.mkdirs() }
                    contentResolver.openInputStream(uri)?.use { inp ->
                        FileOutputStream(dst).use { out -> inp.copyTo(out) }
                    } ?: error("Не удалось открыть выбранный .lyud файл")
                    val m = repository.readManifest(dst)
                    uiState.value = uiState.value.copy(
                        localLyudFile = dst,
                        errorMessage = null,
                        successMessage = "Выбран локальный патч ${m.name} (${m.targetVersionName})"
                    )
                }.onFailure { t ->
                    uiState.value = uiState.value.copy(
                        errorMessage = "Ошибка чтения .lyud: ${t.message}"
                    )
                }
            }
        }
    }

    private val uninstallLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        lifecycleScope.launch {
            refreshInstalledStatus()
            val pending = uiState.value.pendingInstallSet
            if (pending != null && uiState.value.installed.status == InstalledStatus.NOT_INSTALLED) {
                commitPreparedInstall(pending)
            } else if (pending != null) {
                uiState.value = uiState.value.copy(
                    isPatching = false,
                    showUninstallDialog = false,
                    errorMessage = "Оригинальная Яндекс Музыка не была удалена. Удалите её и нажмите «Установить» повторно."
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        keystoreManager = LocalKeystoreManager(this)
        detector = PackageDetector(this, keystoreManager)
        repository = PatchRepository(this)
        patcher = LyudskoePatcher(this, keystoreManager, detector, repository)
        installer = SessionInstaller(this)

        observeInstallEvents()
        refreshAll(userInitiated = false)

        setContent {
            ManagerScreen(
                state = uiState.value,
                onCheckUpdates = { refreshAll(userInitiated = true) },
                onUpdateManager = {
                    uiState.value = uiState.value.copy(showManagerUpdateDialog = false)
                    startManagerSelfUpdate()
                },
                onDismissManagerUpdateDialog = {
                    uiState.value = uiState.value.copy(showManagerUpdateDialog = false)
                },
                onDismissPatchUpdateDialog = {
                    uiState.value = uiState.value.copy(showPatchUpdateDialog = false)
                },
                onToggleSafeMode = { enabled ->
                    uiState.value = uiState.value.copy(safeModeUniversal = enabled)
                },
                onPatchInstalled = {
                    uiState.value = uiState.value.copy(showPatchUpdateDialog = false)
                    val s = uiState.value
                    val src = when {
                        s.installed.status == InstalledStatus.OFFICIAL_COMPATIBLE ||
                            s.installed.status == InstalledStatus.OFFICIAL_ANY_VERSION ->
                            LyudskoePatcher.SourceInput.InstalledApp(s.installed)
                        s.hasCachedOfficialBackup ->
                            LyudskoePatcher.SourceInput.CachedOfficialBackup
                        s.installed.status == InstalledStatus.PATCHED_BY_MANAGER ||
                            (s.installed.status == InstalledStatus.PATCHED_OTHER && s.installed.isLyudskoeMod) ->
                            LyudskoePatcher.SourceInput.AlreadyPatchedInPlace(s.installed)
                        else ->
                            LyudskoePatcher.SourceInput.CachedOfficialBackup
                    }
                    startPatchFlow(src)
                },
                onPickApkFile = {
                    pickApkLauncher.launch(arrayOf("*/*"))
                },
                onPickLocalLyud = {
                    pickLyudLauncher.launch(arrayOf("*/*"))
                },
                onClearLocalLyud = {
                    uiState.value = uiState.value.copy(localLyudFile = null, successMessage = null)
                },
                onConfirmUninstallAndInstall = {
                    uiState.value = uiState.value.copy(showUninstallDialog = false)
                    uninstallLauncher.launch(installer.buildUninstallOfficialIntent())
                },
                onDismissUninstallDialog = {
                    uiState.value = uiState.value.copy(showUninstallDialog = false, isPatching = false)
                },
                onResumePreparedInstall = {
                    val pending = uiState.value.pendingInstallSet
                    if (pending != null) {
                        lifecycleScope.launch { commitPreparedInstall(pending) }
                    }
                },
                onOpenMusic = {
                    val launch = packageManager.getLaunchIntentForPackage(PackageDetector.TARGET_PACKAGE)
                    if (launch != null) startActivity(launch)
                },
                onOpenUrl = { url ->
                    runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    }
                }
            )
        }
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch { refreshInstalledStatus() }
        val now = System.currentTimeMillis()
        if (!uiState.value.isPatching && !uiState.value.isUpdatingManager && now - lastAutoCheckMs > 10 * 60_000L) {
            refreshAll(userInitiated = false)
        }
    }

    private fun observeInstallEvents() {
        lifecycleScope.launch {
            InstallEventBus.events.collect { ev ->
                if (activeInstallIsSelfUpdate) {
                    when (ev) {
                        is InstallEvent.PendingUserAction -> {
                            uiState.value = uiState.value.copy(managerUpdateProgress = "Подтвердите обновление менеджера...")
                            runCatching { startActivity(ev.confirmIntent) }
                        }
                        is InstallEvent.Success -> {
                            activeInstallIsSelfUpdate = false
                            uiState.value = uiState.value.copy(
                                isUpdatingManager = false,
                                managerUpdateProgress = null,
                                successMessage = "ЛЮДСКОЕ Manager обновлён!"
                            )
                        }
                        is InstallEvent.Failure -> {
                            activeInstallIsSelfUpdate = false
                            uiState.value = uiState.value.copy(
                                isUpdatingManager = false,
                                managerUpdateProgress = null,
                                errorMessage = "Не удалось обновить менеджер: ${ev.message}"
                            )
                        }
                    }
                    return@collect
                }

                when (ev) {
                    is InstallEvent.PendingUserAction -> {
                        updateStep("install", running = true, done = false, error = false, detail = "Подтвердите установку в системном окне...")
                        runCatching { startActivity(ev.confirmIntent) }
                    }
                    is InstallEvent.Success -> {
                        pendingPatchRevisionToSave?.let { repository.saveInstalledPatchRevision(it) }
                        pendingPatchRevisionToSave = null
                        updateStep("install", running = false, done = true, error = false, detail = "ЛЮДСКОЕ успешно установлено!")
                        refreshInstalledStatus()
                        uiState.value = uiState.value.copy(
                            isPatching = false,
                            pendingInstallSet = null,
                            errorMessage = null,
                            successMessage = "Яндекс Музыка ЛЮДСКОЕ успешно установлена!"
                        )
                    }
                    is InstallEvent.Failure -> {
                        updateStep("install", running = false, done = false, error = true, detail = ev.message)
                        uiState.value = uiState.value.copy(
                            isPatching = false,
                            errorMessage = "Установка не завершена: ${ev.message}"
                        )
                    }
                }
            }
        }
    }

    private fun refreshAll(userInitiated: Boolean) {
        lastAutoCheckMs = System.currentTimeMillis()
        lifecycleScope.launch {
            refreshInstalledStatus()
            uiState.value = uiState.value.copy(
                releaseLoading = true,
                releaseError = null,
                errorMessage = if (userInitiated) null else uiState.value.errorMessage,
                successMessage = if (userInitiated) null else uiState.value.successMessage
            )
            runCatching { repository.fetchLatestRelease() }
                .onSuccess { rel ->
                    uiState.value = uiState.value.copy(
                        release = rel,
                        releaseLoading = false,
                        releaseError = null
                    )
                    val s = uiState.value
                    if (s.hasManagerUpdate && (userInitiated || !autoUpdateDialogShownOnce)) {
                        autoUpdateDialogShownOnce = true
                        uiState.value = uiState.value.copy(showManagerUpdateDialog = true)
                    } else if (s.hasPatchUpdate && (userInitiated || !autoPatchDialogShownOnce)) {
                        autoPatchDialogShownOnce = true
                        uiState.value = uiState.value.copy(showPatchUpdateDialog = true)
                    }
                    if (userInitiated) {
                        val msg = when {
                            s.hasManagerUpdate -> "Найдено обновление менеджера v${rel.remoteManagerVersionName ?: rel.remoteManagerVersionCode}!"
                            s.hasPatchUpdate -> "Доступно обновление Яндекс Музыки ЛЮДСКОЕ (${s.effectiveAvailablePatchRevision})!"
                            else -> "Проверено: менеджер v${BuildConfig.VERSION_NAME} и патч ${s.effectiveAvailablePatchRevision} актуальны."
                        }
                        uiState.value = uiState.value.copy(successMessage = msg)
                    }
                }
                .onFailure { t ->
                    uiState.value = uiState.value.copy(
                        releaseLoading = false,
                        releaseError = t.message ?: "Не удалось проверить релизы на GitHub"
                    )
                }
        }
    }

    private suspend fun refreshInstalledStatus() {
        val info = detector.inspectInstalled()
        val isLegacyOldUi = info.versionName?.let { it.startsWith("2024.") || it.startsWith("2023.") } == true
        val effectiveRev = info.embeddedPatchRevision
            ?: if (info.status == InstalledStatus.PATCHED_BY_MANAGER) repository.getInstalledPatchRevision() else null
        uiState.value = uiState.value.copy(
            installed = info,
            installedPatchRevision = effectiveRev,
            hasCachedOfficialBackup = patcher.hasCachedOfficialBackup(),
            safeModeUniversal = if (isLegacyOldUi) true else uiState.value.safeModeUniversal
        )
    }

    private fun ensureCanInstallPackages(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
            runCatching { startActivity(intent) }
            uiState.value = uiState.value.copy(
                errorMessage = "Разрешите «Установку неизвестных приложений» для ЛЮДСКОЕ Manager в открывшихся настройках, затем нажмите кнопку снова."
            )
            return false
        }
        return true
    }

    private fun startManagerSelfUpdate() {
        val rel = uiState.value.release ?: return
        if (uiState.value.isUpdatingManager || uiState.value.isPatching) return
        if (!ensureCanInstallPackages()) return

        lifecycleScope.launch {
            uiState.value = uiState.value.copy(
                isUpdatingManager = true,
                managerUpdateProgress = "Загрузка LyudskoeManager.apk с GitHub...",
                errorMessage = null,
                successMessage = null
            )
            try {
                val apkFile = repository.downloadManagerApk(rel) { doneBytes, totalBytes ->
                    val pct = if (totalBytes > 0) (doneBytes * 100 / totalBytes).toInt() else 0
                    val mbDone = String.format("%.1f", doneBytes / (1024.0 * 1024.0))
                    val mbTotal = if (totalBytes > 0) String.format("%.1f", totalBytes / (1024.0 * 1024.0)) else "?"
                    runOnUiThread {
                        uiState.value = uiState.value.copy(
                            managerUpdateProgress = "Загрузка менеджера: $mbDone / $mbTotal МБ ($pct%)"
                        )
                    }
                }
                activeInstallIsSelfUpdate = true
                uiState.value = uiState.value.copy(managerUpdateProgress = "Запуск установки обновления...")
                installer.installApks(listOf(apkFile), BuildConfig.APPLICATION_ID)
            } catch (t: Throwable) {
                activeInstallIsSelfUpdate = false
                uiState.value = uiState.value.copy(
                    isUpdatingManager = false,
                    managerUpdateProgress = null,
                    errorMessage = "Ошибка обновления менеджера: ${t.message}"
                )
            }
        }
    }

    private fun initialSteps(): List<PatchStep> = listOf(
        PatchStep("download", "Получение патча (.lyud)"),
        PatchStep("manifest", "Проверка манифеста патча"),
        PatchStep("extract", "Извлечение официальной Яндекс Музыки"),
        PatchStep("verify", "Проверка целостности base.apk (SHA-256)"),
        PatchStep("patch", "Применение бинарных патчей (zstd + 16 КБ)"),
        PatchStep("sign", "Локальная подпись APK (v2 + v3)"),
        PatchStep("install", "Установка через PackageInstaller")
    )

    private fun updateStep(id: String, running: Boolean, done: Boolean, error: Boolean, detail: String) {
        val nextState = when {
            error -> StepState.ERROR
            done -> StepState.DONE
            running -> StepState.RUNNING
            else -> StepState.PENDING
        }
        val updated = uiState.value.steps.map { step ->
            if (step.id == id) step.copy(state = nextState, detail = detail) else step
        }
        uiState.value = uiState.value.copy(steps = updated)
    }

    private fun startPatchFlow(source: LyudskoePatcher.SourceInput) {
        if (uiState.value.isPatching || uiState.value.isUpdatingManager) return

        lifecycleScope.launch {
            activeInstallIsSelfUpdate = false
            uiState.value = uiState.value.copy(
                isPatching = true,
                steps = initialSteps(),
                errorMessage = null,
                successMessage = null,
                pendingInstallSet = null
            )

            try {
                val isKnownNonDeltaInstalled = source is LyudskoePatcher.SourceInput.InstalledApp &&
                    source.info.status == InstalledStatus.OFFICIAL_ANY_VERSION
                val isInPlaceRefresh = source is LyudskoePatcher.SourceInput.AlreadyPatchedInPlace

                val lyudFile: File? = when {
                    uiState.value.localLyudFile != null -> {
                        val f = uiState.value.localLyudFile!!
                        pendingPatchRevisionToSave = "local_${f.length()}"
                        updateStep("download", running = false, done = true, error = false, detail = f.name)
                        f
                    }
                    isInPlaceRefresh -> {
                        updateStep("download", running = true, done = false, error = false, detail = "Проверка свежего патча (.lyud) для обновления 1-в-1 поверх...")
                        val rel = runCatching {
                            repository.fetchLatestRelease().also {
                                uiState.value = uiState.value.copy(release = it)
                            }
                        }.getOrNull()
                        val useBundled = rel == null ||
                            PatchRepository.comparePatchRevision(PatchRepository.BUNDLED_PATCH_REVISION, rel.patchRevision) >= 0

                        val resolved: File? = if (useBundled) {
                            pendingPatchRevisionToSave = PatchRepository.BUNDLED_PATCH_REVISION
                            repository.extractBundledLyud()
                        } else {
                            pendingPatchRevisionToSave = rel!!.patchRevision
                            runCatching {
                                repository.downloadPatchBundle(rel) { doneBytes, totalBytes ->
                                    val pct = if (totalBytes > 0) (doneBytes * 100 / totalBytes).toInt() else 0
                                    val mbDone = String.format("%.1f", doneBytes / (1024.0 * 1024.0))
                                    val mbTotal = String.format("%.1f", totalBytes / (1024.0 * 1024.0))
                                    runOnUiThread {
                                        updateStep("download", running = true, done = false, error = false, detail = "Загрузка ${rel.assetName}: $mbDone / $mbTotal МБ ($pct%)")
                                    }
                                }
                            }.getOrNull() ?: repository.extractBundledLyud()
                        }

                        updateStep(
                            "download",
                            running = false,
                            done = true,
                            error = false,
                            detail = if (useBundled) {
                                "Встроенный патч ${PatchRepository.BUNDLED_PATCH_REVISION} — обновление 1-в-1 поверх (данные и лайки сохранятся)"
                            } else {
                                "${resolved?.name ?: "Патч"} — обновление поверх (данные и лайки сохранятся)"
                            }
                        )
                        resolved
                    }
                    isKnownNonDeltaInstalled -> {
                        pendingPatchRevisionToSave = "universal_${BuildConfig.VERSION_NAME}"
                        updateStep(
                            "download",
                            running = false,
                            done = true,
                            error = false,
                            detail = "Встроенный универсальный движок v${BuildConfig.VERSION_NAME} (загрузка .lyud не требуется)"
                        )
                        null
                    }
                    else -> {
                        updateStep("download", running = true, done = false, error = false, detail = "Проверка патча (.lyud)...")
                        val rel = runCatching {
                            repository.fetchLatestRelease().also {
                                uiState.value = uiState.value.copy(release = it)
                            }
                        }.getOrNull()
                        val useBundled = rel == null ||
                            PatchRepository.comparePatchRevision(PatchRepository.BUNDLED_PATCH_REVISION, rel.patchRevision) >= 0

                        val resolved: File? = if (useBundled) {
                            pendingPatchRevisionToSave = PatchRepository.BUNDLED_PATCH_REVISION
                            repository.extractBundledLyud()
                        } else {
                            pendingPatchRevisionToSave = rel!!.patchRevision
                            runCatching {
                                repository.downloadPatchBundle(rel) { doneBytes, totalBytes ->
                                    val pct = if (totalBytes > 0) (doneBytes * 100 / totalBytes).toInt() else 0
                                    val mbDone = String.format("%.1f", doneBytes / (1024.0 * 1024.0))
                                    val mbTotal = String.format("%.1f", totalBytes / (1024.0 * 1024.0))
                                    runOnUiThread {
                                        updateStep("download", running = true, done = false, error = false, detail = "Загрузка ${rel.assetName}: $mbDone / $mbTotal МБ ($pct%)")
                                    }
                                }
                            }.getOrNull() ?: repository.extractBundledLyud()
                        }

                        if (resolved != null) {
                            updateStep(
                                "download",
                                running = false,
                                done = true,
                                error = false,
                                detail = if (useBundled) "Встроенный точный .lyud (${PatchRepository.BUNDLED_PATCH_REVISION})" else resolved.name
                            )
                        } else {
                            pendingPatchRevisionToSave = "universal_${BuildConfig.VERSION_NAME}"
                            updateStep("download", running = false, done = true, error = false, detail = "Используем встроенный универсальный движок")
                        }
                        resolved
                    }
                }

                val prepared = patcher.runPatchPipeline(
                    source = source,
                    lyudFile = lyudFile,
                    installedInfo = uiState.value.installed,
                    safeModeOnly = uiState.value.safeModeUniversal,
                    onStepUpdate = { id, r, d, e, detail ->
                        runOnUiThread { updateStep(id, r, d, e, detail) }
                    }
                )

                uiState.value = uiState.value.copy(
                    pendingInstallSet = prepared,
                    hasCachedOfficialBackup = patcher.hasCachedOfficialBackup()
                )

                if (prepared.needsUninstallFirst) {
                    val isExternalLyudskoe = uiState.value.installed.status == InstalledStatus.PATCHED_OTHER &&
                        uiState.value.installed.isLyudskoeMod
                    updateStep(
                        "install",
                        running = true,
                        done = false,
                        error = false,
                        detail = if (isExternalLyudskoe) {
                            "Обнаружена внешняя подпись ЛЮДСКОЕ — сохраните локальные лайки перед переустановкой"
                        } else {
                            "Требуется единоразово удалить оригинал (дальнейшие обновления — патчингом поверх)"
                        }
                    )
                    uiState.value = uiState.value.copy(showUninstallDialog = true)
                } else {
                    commitPreparedInstall(prepared)
                }
            } catch (t: Throwable) {
                val activeId = uiState.value.steps.firstOrNull { it.state == StepState.RUNNING }?.id ?: "patch"
                updateStep(activeId, running = false, done = false, error = true, detail = t.message ?: t.javaClass.simpleName)
                uiState.value = uiState.value.copy(
                    isPatching = false,
                    errorMessage = t.message ?: "Неизвестная ошибка патчера"
                )
            }
        }
    }

    private suspend fun commitPreparedInstall(prepared: PreparedInstallSet) {
        if (!ensureCanInstallPackages()) {
            uiState.value = uiState.value.copy(isPatching = false)
            return
        }
        try {
            activeInstallIsSelfUpdate = false
            updateStep("install", running = true, done = false, error = false, detail = "Передача ${prepared.signedApks.size} APK в Android PackageInstaller...")
            installer.installApks(prepared.signedApks, PackageDetector.TARGET_PACKAGE)
        } catch (t: Throwable) {
            updateStep("install", running = false, done = false, error = true, detail = t.message ?: "Ошибка PackageInstaller")
            uiState.value = uiState.value.copy(
                isPatching = false,
                errorMessage = "Не удалось запустить установку: ${t.message}"
            )
        }
    }
}
