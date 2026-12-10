package ru.tsifrokayf.lyudskoe.manager.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.tsifrokayf.lyudskoe.manager.BuildConfig
import ru.tsifrokayf.lyudskoe.manager.R
import ru.tsifrokayf.lyudskoe.manager.model.InstalledStatus
import ru.tsifrokayf.lyudskoe.manager.model.PatchStep
import ru.tsifrokayf.lyudskoe.manager.model.StepState
import ru.tsifrokayf.lyudskoe.manager.patch.PatchRepository

private val BgDark = Color(0xFF0F0F12)
private val CardDark = Color(0xFF1A1A20)
private val CardBorder = Color(0xFF2B2B35)
private val GoldAccent = Color(0xFFFFD426)
private val TextPrimary = Color(0xFFF5F5F7)
private val TextSecondary = Color(0xFFA0A3B1)
private val GreenOk = Color(0xFF4ADE80)
private val RedErr = Color(0xFFF87171)

private val LyudskoeColorScheme = darkColorScheme(
    primary = GoldAccent,
    onPrimary = Color(0xFF141418),
    background = BgDark,
    surface = CardDark,
    onBackground = TextPrimary,
    onSurface = TextPrimary
)

@Composable
fun ManagerScreen(
    state: ManagerUiState,
    onCheckUpdates: () -> Unit,
    onUpdateManager: () -> Unit,
    onDismissManagerUpdateDialog: () -> Unit,
    onDismissPatchUpdateDialog: () -> Unit,
    onToggleSafeMode: (Boolean) -> Unit,
    onPatchInstalled: () -> Unit,
    onPickApkFile: () -> Unit,
    onPickLocalLyud: () -> Unit,
    onClearLocalLyud: () -> Unit,
    onConfirmUninstallAndInstall: () -> Unit,
    onDismissUninstallDialog: () -> Unit,
    onResumePreparedInstall: () -> Unit,
    onOpenMusic: () -> Unit,
    onOpenUrl: (String) -> Unit
) {
    val busy = state.isPatching || state.isUpdatingManager

    MaterialTheme(colorScheme = LyudskoeColorScheme) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = BgDark
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.cover_lyudskoe),
                        contentDescription = "ЛЮДСКОЕ",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(54.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .border(1.dp, GoldAccent.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "ЛЮДСКОЕ Manager",
                            fontSize = 21.sp,
                            fontWeight = FontWeight.Bold,
                            color = TextPrimary
                        )
                        Text(
                            text = "v${BuildConfig.VERSION_NAME} • автор Tsifrokayf",
                            fontSize = 12.sp,
                            color = TextSecondary
                        )
                    }
                    IconButton(onClick = onCheckUpdates, enabled = !busy) {
                        if (state.releaseLoading) {
                            CircularProgressIndicator(
                                color = GoldAccent,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(20.dp)
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Проверить обновления с GitHub",
                                tint = GoldAccent
                            )
                        }
                    }
                }

                // Manager Self-Update Banner (when newer Manager APK exists on GitHub)
                if (state.hasManagerUpdate || state.isUpdatingManager) {
                    val rel = state.release
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(GoldAccent.copy(alpha = 0.14f))
                            .border(1.dp, GoldAccent.copy(alpha = 0.55f), RoundedCornerShape(18.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Доступно обновление ЛЮДСКОЕ Manager ${rel?.remoteManagerVersionName?.let { "v$it" } ?: ""}",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = GoldAccent
                        )
                        Text(
                            text = state.managerUpdateProgress
                                ?: "Текущая версия: v${BuildConfig.VERSION_NAME}. Скачать и установить обновление напрямую с GitHub?",
                            fontSize = 13.sp,
                            color = TextPrimary
                        )
                        Button(
                            onClick = onUpdateManager,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = GoldAccent,
                                contentColor = Color(0xFF141418)
                            )
                        ) {
                            Icon(Icons.Rounded.Download, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                if (state.isUpdatingManager) "Загрузка обновления…" else "Обновить ЛЮДСКОЕ Manager",
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                // Yandex Music Patch Update Banner (prominent alert when installed ЛЮДСКОЕ is outdated)
                if (state.hasPatchUpdate && !state.hasManagerUpdate && !state.isUpdatingManager) {
                    val targetRev = state.effectiveAvailablePatchRevision
                    val curRevLabel = state.installedPatchRevision ?: "устаревшая сборка"
                    val isExternalSig = state.installed.status == InstalledStatus.PATCHED_OTHER
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(GoldAccent.copy(alpha = 0.14f))
                            .border(1.dp, GoldAccent.copy(alpha = 0.55f), RoundedCornerShape(18.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Доступно обновление Яндекс Музыки ($targetRev)",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = GoldAccent
                        )
                        Text(
                            text = "Установлен патч: $curRevLabel → новый: $targetRev. " +
                                if (isExternalSig) {
                                    "Текущая ЯМ подписана внешним ключом: перед переходом на Менеджер экспортируйте локальные лайки (Настройки → ЛЮДСКОЕ → Экспорт локальных лайков). Все дальнейшие обновления будут ставиться патчингом поверх без потери данных."
                                } else {
                                    "Обновление пройдёт патчингом 1-в-1 поверх (Rust + Liquid Glass + Pro EQ) — аккаунт, настройки и локальная база лайков полностью сохранятся."
                                },
                            fontSize = 13.sp,
                            color = TextPrimary
                        )
                        Button(
                            onClick = onPatchInstalled,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = GoldAccent,
                                contentColor = Color(0xFF141418)
                            )
                        ) {
                            Icon(Icons.Rounded.SystemUpdate, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "Обновить Яндекс Музыку сейчас",
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                // Status Card
                StatusCard(
                    state = state,
                    onOpenMusic = onOpenMusic,
                    onCheckUpdates = onCheckUpdates,
                    busy = busy
                )

                // Local .lyud override chip if selected
                if (state.localLyudFile != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(GoldAccent.copy(alpha = 0.12f))
                            .border(1.dp, GoldAccent.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Локальный патч: ${state.localLyudFile.name}",
                            color = GoldAccent,
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = onClearLocalLyud, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Rounded.Close, contentDescription = "Сбросить", tint = GoldAccent)
                        }
                    }
                }

                // Primary Actions Card
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(CardDark)
                        .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val isAnyLyudskoeInstalled = state.installed.status == InstalledStatus.PATCHED_BY_MANAGER ||
                        (state.installed.status == InstalledStatus.PATCHED_OTHER && state.installed.isLyudskoeMod)
                    val canPatchDirectly = state.installed.status == InstalledStatus.OFFICIAL_COMPATIBLE ||
                        state.installed.status == InstalledStatus.OFFICIAL_ANY_VERSION ||
                        isAnyLyudskoeInstalled ||
                        state.hasCachedOfficialBackup

                    val primaryText = when {
                        state.installed.status == InstalledStatus.OFFICIAL_COMPATIBLE ->
                            "Пропатчить Яндекс Музыку (точный .lyud)"
                        state.installed.status == InstalledStatus.OFFICIAL_ANY_VERSION ->
                            "Пропатчить ${state.installed.versionName?.substringBefore(' ') ?: "Яндекс Музыку"} (универсально)"
                        isAnyLyudskoeInstalled && state.hasCachedOfficialBackup && state.hasPatchUpdate ->
                            "Обновить Яндекс Музыку до ${state.effectiveAvailablePatchRevision}"
                        isAnyLyudskoeInstalled && state.hasCachedOfficialBackup ->
                            "Пересобрать ЛЮДСКОЕ из кэша"
                        state.hasCachedOfficialBackup ->
                            "Установить ЛЮДСКОЕ из кэша"
                        isAnyLyudskoeInstalled && state.hasPatchUpdate ->
                            "Обновить Яндекс Музыку до ${state.effectiveAvailablePatchRevision}"
                        isAnyLyudskoeInstalled ->
                            "Обновить ЛЮДСКОЕ поверх (1-в-1, без потери данных)"
                        else ->
                            "Установите любую Яндекс Музыку или выберите .apks"
                    }

                    Button(
                        onClick = onPatchInstalled,
                        enabled = !busy && canPatchDirectly,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = GoldAccent,
                            contentColor = Color(0xFF141418),
                            disabledContainerColor = GoldAccent.copy(alpha = 0.25f),
                            disabledContentColor = TextSecondary
                        )
                    ) {
                        Icon(Icons.Rounded.SystemUpdate, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(primaryText, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    }

                    OutlinedButton(
                        onClick = onPickApkFile,
                        enabled = !busy,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPrimary)
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, tint = GoldAccent)
                        Spacer(Modifier.width(8.dp))
                        Text("Выбрать .apks / .apk вручную", fontSize = 14.sp)
                    }

                    // Compatibility mode toggle for older 2024.x builds (skips UI hooks)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(BgDark.copy(alpha = 0.6f))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Совместимый режим (2024 / старый UI)",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = TextPrimary
                            )
                            Text(
                                text = "Только аудио + титры без цензуры, без UI-хуков",
                                fontSize = 11.sp,
                                color = TextSecondary
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = state.safeModeUniversal,
                            onCheckedChange = onToggleSafeMode,
                            enabled = !busy,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color(0xFF141418),
                                checkedTrackColor = GoldAccent
                            )
                        )
                    }

                    if (state.pendingInstallSet != null && !busy) {
                        Button(
                            onClick = onResumePreparedInstall,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = GreenOk,
                                contentColor = Color(0xFF0A140F)
                            )
                        ) {
                            Text("Установить собранные APK", fontWeight = FontWeight.Bold)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        TextButton(onClick = onPickLocalLyud, enabled = !busy) {
                            Text("Выбрать свой .lyud", color = TextSecondary, fontSize = 12.sp)
                        }
                        TextButton(onClick = { onOpenUrl(PatchRepository.GITHUB_URL) }) {
                            Icon(Icons.Rounded.Code, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("GitHub", color = TextSecondary, fontSize = 12.sp)
                        }
                    }
                }

                // Messages
                state.successMessage?.let { msg ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(GreenOk.copy(alpha = 0.14f))
                            .border(1.dp, GreenOk.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
                            .padding(14.dp)
                    ) {
                        Text(msg, color = GreenOk, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                }

                state.errorMessage?.let { err ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(RedErr.copy(alpha = 0.14f))
                            .border(1.dp, RedErr.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
                            .padding(14.dp)
                    ) {
                        Text(err, color = RedErr, fontSize = 13.sp)
                    }
                }

                // Live Step-by-Step Pipeline Card (Revenge Manager style)
                if (state.steps.isNotEmpty()) {
                    StepsCard(steps = state.steps)
                }

                // Release Changelog Card
                state.release?.let { rel ->
                    if (rel.changelog.isNotBlank()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(CardDark)
                                .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "Что нового (${rel.tagName})",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = TextPrimary
                            )
                            Text(
                                text = rel.changelog,
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                color = TextSecondary
                            )
                        }
                    }
                }

                // Donate Card («Людская шаурма» — автор Tsifrokayf)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(
                            Brush.horizontalGradient(
                                listOf(Color(0xFF231E14), Color(0xFF1A1A20))
                            )
                        )
                        .border(1.dp, GoldAccent.copy(alpha = 0.35f), RoundedCornerShape(18.dp))
                        .clickable { onOpenUrl(PatchRepository.DONATE_URL) }
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.cover_shaurma),
                        contentDescription = "Людская шаурма",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(12.dp))
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "🌯 Донат на людскую шаурму",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = GoldAccent
                        )
                        Text(
                            text = "Поддержать автора Tsifrokayf",
                            fontSize = 13.sp,
                            color = TextSecondary
                        )
                    }
                }

                // Legal Disclaimer Footer
                Text(
                    text = "ЛЮДСКОЕ Manager не распространяет APK Яндекс Музыки и не хранит аудиофайлы. " +
                        "Патч (.lyud) содержит только бинарные отличия и применяется локально к вашему официальному приложению. " +
                        "Вся ответственность за использование лежит на пользователе и на сервисе Яндекс, размещающем каталог.",
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = TextSecondary.copy(alpha = 0.72f),
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                )
            }
        }

        if (state.showManagerUpdateDialog && state.release != null) {
            val rel = state.release
            val verLabel = rel.remoteManagerVersionName?.let { "v$it" } ?: "v${rel.remoteManagerVersionCode}"
            AlertDialog(
                onDismissRequest = onDismissManagerUpdateDialog,
                containerColor = CardDark,
                title = {
                    Text(
                        "Доступно обновление менеджера $verLabel",
                        color = GoldAccent,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Text(
                        "Текущая версия: v${BuildConfig.VERSION_NAME}\n" +
                            "Новая версия на GitHub: $verLabel (${rel.tagName})\n\n" +
                            (rel.changelog.take(450).ifBlank { "Улучшения стабильности и новые исправления." }),
                        color = TextSecondary,
                        fontSize = 13.sp
                    )
                },
                confirmButton = {
                    Button(
                        onClick = onUpdateManager,
                        colors = ButtonDefaults.buttonColors(containerColor = GoldAccent, contentColor = Color(0xFF141418))
                    ) {
                        Text("Обновить сейчас", fontWeight = FontWeight.SemiBold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismissManagerUpdateDialog) {
                        Text("Позже", color = TextSecondary)
                    }
                }
            )
        }

        if (state.showPatchUpdateDialog && state.release != null) {
            val rel = state.release
            val curRevLabel = state.installedPatchRevision ?: "устаревшая сборка"
            val isExternalSig = state.installed.status == InstalledStatus.PATCHED_OTHER && state.installed.isLyudskoeMod
            AlertDialog(
                onDismissRequest = onDismissPatchUpdateDialog,
                containerColor = CardDark,
                title = {
                    Text(
                        "Доступно обновление Яндекс Музыки",
                        color = GoldAccent,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    val modeHint = if (isExternalSig) {
                        "Внимание: текущая ЯМ установлена с внешней подписью. Перед переходом на Менеджер экспортируйте локальные лайки (Настройки → ЛЮДСКОЕ → Экспорт локальных лайков), после чего все будущие обновления будут ставиться патчингом поверх без удаления."
                    } else {
                        "Обновление пройдёт патчингом поверх — локальная база лайков, аккаунт и кэш полностью сохранятся."
                    }
                    Text(
                        "Установленный патч: $curRevLabel\n" +
                            "Доступный патч: ${state.effectiveAvailablePatchRevision}\n\n" +
                            modeHint + "\n\n" +
                            (rel.changelog.take(400).ifBlank { "Новые исправления и улучшения ЛЮДСКОЕ." }),
                        color = TextSecondary,
                        fontSize = 13.sp
                    )
                },
                confirmButton = {
                    Button(
                        onClick = onPatchInstalled,
                        colors = ButtonDefaults.buttonColors(containerColor = GoldAccent, contentColor = Color(0xFF141418))
                    ) {
                        Text(
                            if (isExternalSig) "Продолжить патчинг" else "Обновить патчингом поверх",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismissPatchUpdateDialog) {
                        Text("Позже", color = TextSecondary)
                    }
                }
            )
        }

        if (state.showUninstallDialog) {
            val isExternalLyudskoe = state.installed.status == InstalledStatus.PATCHED_OTHER &&
                state.installed.isLyudskoeMod
            AlertDialog(
                onDismissRequest = onDismissUninstallDialog,
                containerColor = CardDark,
                title = {
                    Text(
                        if (isExternalLyudskoe) "Сохраните локальные лайки!" else "Замена подписи Яндекс Музыки",
                        color = if (isExternalLyudskoe) GoldAccent else TextPrimary,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            if (isExternalLyudskoe) {
                                "Текущая Яндекс Музыка ЛЮДСКОЕ подписана другим ключом (не этим Менеджером). " +
                                    "Android не позволяет обновить приложение с другой подписью поверх, поэтому удаление очистит локальную базу лайков и настройки.\n\n" +
                                    "1. Нажмите «Открыть ЯМ» → Настройки → ЛЮДСКОЕ → «Экспорт локальных лайков».\n" +
                                    "2. Вернитесь сюда и нажмите «Удалить и установить».\n" +
                                    "3. После перехода на ключ Менеджера все будущие обновления ЯМ будут проходить патчингом поверх без удаления и без потери лайков."
                            } else {
                                "Пропатченный APK и все сплиты уже собраны и подписаны локальным ключом.\n\n" +
                                    "Android не позволяет установить модифицированную версию поверх официальной из-за разной подписи. " +
                                    "Это требуется только один раз — все последующие обновления Яндекс Музыки будут ставиться патчингом поверх с сохранением аккаунта и локальных лайков."
                            },
                            color = TextSecondary,
                            fontSize = 13.5.sp
                        )
                        if (isExternalLyudskoe) {
                            OutlinedButton(
                                onClick = onOpenMusic,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = GoldAccent)
                            ) {
                                Text("Открыть ЯМ для экспорта лайков", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = onConfirmUninstallAndInstall,
                        colors = ButtonDefaults.buttonColors(containerColor = GoldAccent, contentColor = Color(0xFF141418))
                    ) {
                        Text(
                            if (isExternalLyudskoe) "Удалить и установить" else "Продолжить",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismissUninstallDialog) {
                        Text("Отмена", color = TextSecondary)
                    }
                }
            )
        }
    }
}

@Composable
private fun StatusCard(
    state: ManagerUiState,
    onOpenMusic: () -> Unit,
    onCheckUpdates: () -> Unit,
    busy: Boolean
) {
    val isAnyLyudskoe = state.installed.status == InstalledStatus.PATCHED_BY_MANAGER ||
        (state.installed.status == InstalledStatus.PATCHED_OTHER && state.installed.isLyudskoeMod)
    val (badgeColor, badgeText, subtitle) = when {
        isAnyLyudskoe && state.hasPatchUpdate -> Triple(
            GoldAccent,
            "Нужно обновить Яндекс Музыку!",
            "Установлено ЛЮДСКОЕ ${state.installed.versionName ?: ""} (${state.installedPatchRevision ?: "старый патч"}) → вышел ${state.effectiveAvailablePatchRevision}"
        )
        state.installed.status == InstalledStatus.PATCHED_BY_MANAGER -> Triple(
            GreenOk,
            "ЛЮДСКОЕ установлено",
            "Версия ${state.installed.versionName ?: "?"} • патч ${state.installedPatchRevision ?: "актуальный"} • локальная подпись"
        )
        state.installed.status == InstalledStatus.PATCHED_OTHER && state.installed.isLyudskoeMod -> Triple(
            GreenOk,
            "ЛЮДСКОЕ установлено (внешний APK)",
            "Версия ${state.installed.versionName ?: "?"} • патч ${state.installedPatchRevision ?: "неизвестен"}"
        )
        state.installed.status == InstalledStatus.OFFICIAL_COMPATIBLE -> Triple(
            GoldAccent,
            "Готово к патчу (точный режим)",
            "Официальная Яндекс Музыка ${state.installed.versionName} (${state.installed.splitApkPaths.size} сплитов) • полный патч .lyud"
        )
        state.installed.status == InstalledStatus.OFFICIAL_ANY_VERSION -> Triple(
            GoldAccent,
            "Готово к патчу (универсальный режим)",
            "Версия ${state.installed.versionName ?: "?"} (${state.installed.splitApkPaths.size} сплитов) • автопоиск хуков байткода (dexlib2)"
        )
        state.installed.status == InstalledStatus.PATCHED_OTHER -> Triple(
            GoldAccent,
            "Установлен мод (другая подпись)",
            "Версия ${state.installed.versionName ?: "?"} • выберите официальный .apks / .apk вручную"
        )
        else -> Triple(
            TextSecondary,
            "Яндекс Музыка не установлена",
            "Установите любую версию Яндекс Музыки из магазина или выберите .apks / .apk ниже"
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(CardDark)
            .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(badgeColor)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = badgeText,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = TextPrimary,
                modifier = Modifier.weight(1f)
            )
            if (isAnyLyudskoe) {
                TextButton(onClick = onOpenMusic) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = GoldAccent)
                    Text("Открыть", color = GoldAccent, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        Text(text = subtitle, fontSize = 13.sp, color = TextSecondary)

        val managerStatusLine = when {
            state.releaseLoading -> "Проверка релизов и обновлений менеджера на GitHub…"
            state.hasManagerUpdate -> {
                val nextVer = state.release?.remoteManagerVersionName ?: state.release?.remoteManagerVersionCode.toString()
                "Менеджер v${BuildConfig.VERSION_NAME} → доступна v$nextVer!"
            }
            state.release != null -> "Менеджер v${BuildConfig.VERSION_NAME} • актуальная версия (GitHub)"
            else -> "GitHub недоступен (${state.releaseError ?: "нет сети"})"
        }
        val releaseLine = when {
            state.releaseLoading -> ""
            state.release != null && state.release.assetSizeBytes > 0L -> {
                val mb = String.format("%.1f МБ", state.release.assetSizeBytes / (1024.0 * 1024.0))
                "Релиз ${state.release.tagName} • патч ${state.release.patchRevision} ($mb)"
            }
            state.release != null -> "Релиз ${state.release.tagName}"
            else -> "Можно выбрать локальный .lyud или патчить автономно"
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = managerStatusLine,
                    fontSize = 12.sp,
                    fontWeight = if (state.hasManagerUpdate) FontWeight.SemiBold else FontWeight.Normal,
                    color = when {
                        state.hasManagerUpdate -> GoldAccent
                        state.release != null -> GreenOk.copy(alpha = 0.9f)
                        else -> TextSecondary
                    }
                )
                if (releaseLine.isNotEmpty()) {
                    Text(
                        text = releaseLine,
                        fontSize = 11.sp,
                        color = TextSecondary
                    )
                }
            }
            TextButton(onClick = onCheckUpdates, enabled = !busy && !state.releaseLoading) {
                Text("Проверить", color = GoldAccent, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun StepsCard(steps: List<PatchStep>) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(CardDark)
            .border(1.dp, CardBorder, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "Ход патчинга",
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = TextPrimary
        )
        for (step in steps) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top
            ) {
                Box(
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .size(20.dp),
                    contentAlignment = Alignment.Center
                ) {
                    when (step.state) {
                        StepState.DONE -> Icon(Icons.Rounded.CheckCircle, null, tint = GreenOk, modifier = Modifier.size(18.dp))
                        StepState.ERROR -> Icon(Icons.Rounded.Error, null, tint = RedErr, modifier = Modifier.size(18.dp))
                        StepState.RUNNING -> CircularProgressIndicator(
                            color = GoldAccent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp)
                        )
                        StepState.PENDING -> Icon(
                            Icons.Rounded.RadioButtonUnchecked,
                            null,
                            tint = TextSecondary.copy(alpha = 0.5f),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = step.title,
                        fontSize = 13.sp,
                        fontWeight = if (step.state == StepState.RUNNING) FontWeight.SemiBold else FontWeight.Normal,
                        color = when (step.state) {
                            StepState.ERROR -> RedErr
                            StepState.PENDING -> TextSecondary
                            else -> TextPrimary
                        }
                    )
                    if (step.detail.isNotBlank()) {
                        Text(
                            text = step.detail,
                            fontSize = 11.sp,
                            color = if (step.state == StepState.ERROR) RedErr.copy(alpha = 0.9f) else TextSecondary
                        )
                    }
                }
            }
        }
    }
}
