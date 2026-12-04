package ru.tsifrokayf.lyudskoe.manager.apk

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream

sealed class InstallEvent {
    data class PendingUserAction(val confirmIntent: Intent) : InstallEvent()
    data object Success : InstallEvent()
    data class Failure(val status: Int, val message: String) : InstallEvent()
}

object InstallEventBus {
    private val _events = MutableSharedFlow<InstallEvent>(extraBufferCapacity = 8)
    val events = _events.asSharedFlow()

    fun emit(event: InstallEvent) {
        _events.tryEmit(event)
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    InstallEventBus.emit(InstallEvent.PendingUserAction(confirm))
                } else {
                    InstallEventBus.emit(InstallEvent.Failure(status, "Система не вернула диалог установки"))
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                InstallEventBus.emit(InstallEvent.Success)
            }
            else -> {
                InstallEventBus.emit(
                    InstallEvent.Failure(
                        status,
                        message.ifBlank { "Код ошибки PackageInstaller: $status" }
                    )
                )
            }
        }
    }
}

class SessionInstaller(private val context: Context) {

    suspend fun installApks(
        apks: List<File>,
        packageName: String = PackageDetector.TARGET_PACKAGE
    ) = withContext(Dispatchers.IO) {
        require(apks.isNotEmpty()) { "Нет APK-файлов для установки" }

        val installer = context.packageManager.packageInstaller
        val totalSize = apks.sumOf { it.length() }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(packageName)
            setSize(totalSize)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }

        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            val buf = ByteArray(64 * 1024)
            for (apk in apks) {
                session.openWrite(apk.name, 0L, apk.length()).use { out ->
                    FileInputStream(apk).use { fis ->
                        while (true) {
                            val n = fis.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    session.fsync(out)
                }
            }

            val callbackIntent = Intent(context, InstallResultReceiver::class.java).apply {
                action = "ru.tsifrokayf.lyudskoe.manager.INSTALL_RESULT"
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags)
            session.commit(pendingIntent.intentSender)
        } catch (t: Throwable) {
            runCatching { session.abandon() }
            throw t
        } finally {
            runCatching { session.close() }
        }
    }

    fun buildUninstallOfficialIntent(): Intent {
        @Suppress("DEPRECATION")
        return Intent(Intent.ACTION_DELETE, Uri.parse("package:${PackageDetector.TARGET_PACKAGE}")).apply {
            putExtra(Intent.EXTRA_RETURN_RESULT, true)
        }
    }
}
