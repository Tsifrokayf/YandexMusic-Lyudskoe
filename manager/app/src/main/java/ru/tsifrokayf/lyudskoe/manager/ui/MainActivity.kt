package ru.tsifrokayf.lyudskoe.manager.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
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
    val localLyudFile: File? = null,
    val isPatching: Boolean = false,
    val steps: List<PatchStep> = emptyList(),
    val errorMessage: String? = null,
    val successMessage: String? = null,
    val pendingInstallSet: PreparedInstallSet? = null,
    val showUninstallDialog: Boolean = false
)

class MainActivity : ComponentActivity() {

    private lateinit var keystoreManager: LocalKeystoreManager
    private lateinit var detector: PackageDetector
    private lateinit var repository: PatchRepository
    private lateinit var patcher: LyudskoePatcher
    private lateinit var installer: SessionInstaller

    private val uiState = mutableStateOf(ManagerUiState())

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
                    // Validate manifest right away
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
        refreshAll()

        setContent {
            ManagerScreen(
                state = uiState.value,
                onRefresh = { refreshAll() },
                onPatchInstalled = {
                    startPatchFlow(LyudskoePatcher.SourceInput.InstalledApp(uiState.value.installed))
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
    }

    private fun observeInstallEvents() {
        lifecycleScope.launch {
            InstallEventBus.events.collect { ev ->
                when (ev) {
                    is InstallEvent.PendingUserAction -> {
                        updateStep("install", running = true, done = false, error = false, detail = "Подтвердите установку в системном окне...")
                        runCatching { startActivity(ev.confirmIntent) }
                    }
                    is InstallEvent.Success -> {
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

    private fun refreshAll() {
        lifecycleScope.launch {
            refreshInstalledStatus()
            uiState.value = uiState.value.copy(releaseLoading = true, releaseError = null)
            runCatching { repository.fetchLatestRelease() }
                .onSuccess { rel ->
                    uiState.value = uiState.value.copy(
                        release = rel,
                        releaseLoading = false,
                        releaseError = null
                    )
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
        uiState.value = uiState.value.copy(installed = info)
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
        if (uiState.value.isPatching) return

        lifecycleScope.launch {
            uiState.value = uiState.value.copy(
                isPatching = true,
                steps = initialSteps(),
                errorMessage = null,
                successMessage = null,
                pendingInstallSet = null
            )

            try {
                // Step 0: Resolve .lyud bundle (local override or GitHub Releases)
                val lyudFile = uiState.value.localLyudFile ?: run {
                    updateStep("download", running = true, done = false, error = false, detail = "Поиск последнего релиза на GitHub...")
                    val rel = uiState.value.release ?: repository.fetchLatestRelease().also {
                        uiState.value = uiState.value.copy(release = it)
                    }
                    repository.downloadPatchBundle(rel) { doneBytes, totalBytes ->
                        val pct = if (totalBytes > 0) (doneBytes * 100 / totalBytes).toInt() else 0
                        val mbDone = String.format("%.1f", doneBytes / (1024.0 * 1024.0))
                        val mbTotal = if (totalBytes > 0) String.format("%.1f", totalBytes / (1024.0 * 1024.0)) else "?"
                        updateStep("download", running = true, done = false, error = false, detail = "Загрузка ${rel.assetName}: $mbDone / $mbTotal МБ ($pct%)")
                    }
                }
                updateStep("download", running = false, done = true, error = false, detail = lyudFile.name)

                val prepared = patcher.runPatchPipeline(
                    source = source,
                    lyudFile = lyudFile,
                    installedInfo = uiState.value.installed,
                    onStepUpdate = { id, r, d, e, detail ->
                        runOnUiThread { updateStep(id, r, d, e, detail) }
                    }
                )

                uiState.value = uiState.value.copy(pendingInstallSet = prepared)

                if (prepared.needsUninstallFirst) {
                    updateStep(
                        "install",
                        running = true,
                        done = false,
                        error = false,
                        detail = "Требуется удалить официальную версию перед установкой пропатченной"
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
        try {
            updateStep("install", running = true, done = false, error = false, detail = "Передача ${prepared.signedApks.size} APK в Android PackageInstaller...")
            installer.installApks(prepared.signedApks)
        } catch (t: Throwable) {
            updateStep("install", running = false, done = false, error = true, detail = t.message ?: "Ошибка PackageInstaller")
            uiState.value = uiState.value.copy(
                isPatching = false,
                errorMessage = "Не удалось запустить установку: ${t.message}"
            )
        }
    }
}
