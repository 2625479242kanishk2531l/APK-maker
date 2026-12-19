package com.example.engine.install

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.example.model.BuildArtifact
import com.example.model.InstallStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileInputStream

/**
 * Handles real Android PackageInstaller APK installation sessions, unknown-sources
 * permission checks, user confirmation prompts, cancellation, and result callbacks.
 */
class ApkInstallerManager(private val context: Context) {

    private val _installStatus = MutableStateFlow<InstallStatus>(InstallStatus.Idle)
    val installStatus: StateFlow<InstallStatus> = _installStatus.asStateFlow()

    private var activeReceiver: BroadcastReceiver? = null
    private val installAction = "${context.packageName}.ACTION_APK_INSTALL_STATUS"

    fun canRequestPackageInstalls(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun createUnknownAppSourcesSettingsIntent(): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun installApk(
        artifact: BuildArtifact,
        onLaunchUserPrompt: (Intent) -> Unit
    ) {
        val apkFile = File(artifact.filePath)
        if (!apkFile.isFile) {
            _installStatus.value = InstallStatus.Failed(artifact.fileName, "APK file not found on disk.")
            return
        }

        if (!artifact.isSigned || !artifact.signatureVerified) {
            _installStatus.value = InstallStatus.Failed(
                artifact.fileName,
                "APK signature is unverified; Android requires a validly signed APK to install."
            )
            return
        }

        if (!canRequestPackageInstalls()) {
            _installStatus.value = InstallStatus.PermissionRequired(
                "Allow 'Install unknown apps' for ZIP2APK Builder in Android Settings to install this APK."
            )
            return
        }

        _installStatus.value = InstallStatus.Preparing(artifact.fileName)
        unregisterReceiverIfNeeded()

        var session: PackageInstaller.Session? = null
        try {
            val packageInstaller = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            val sessionId = packageInstaller.createSession(params)
            session = packageInstaller.openSession(sessionId)

            session.openWrite("base.apk", 0, apkFile.length()).use { out ->
                FileInputStream(apkFile).use { input ->
                    input.copyTo(out, bufferSize = 16 * 1024)
                }
                session.fsync(out)
            }

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent == null) return
                    val status = intent.getIntExtra(
                        PackageInstaller.EXTRA_STATUS,
                        PackageInstaller.STATUS_FAILURE
                    )
                    val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    when (status) {
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            @Suppress("DEPRECATION")
                            val confirmIntent = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                            if (confirmIntent != null) {
                                _installStatus.value = InstallStatus.PendingUserConfirmation(artifact.fileName)
                                onLaunchUserPrompt(confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            } else {
                                _installStatus.value = InstallStatus.Failed(
                                    artifact.fileName,
                                    "Missing system confirmation intent."
                                )
                                unregisterReceiverIfNeeded()
                            }
                        }
                        PackageInstaller.STATUS_SUCCESS -> {
                            _installStatus.value = InstallStatus.Succeeded(artifact.fileName)
                            unregisterReceiverIfNeeded()
                        }
                        PackageInstaller.STATUS_FAILURE_ABORTED -> {
                            _installStatus.value = InstallStatus.Cancelled(artifact.fileName)
                            unregisterReceiverIfNeeded()
                        }
                        else -> {
                            _installStatus.value = InstallStatus.Failed(
                                artifact.fileName,
                                message ?: "Installation failed (status $status)."
                            )
                            unregisterReceiverIfNeeded()
                        }
                    }
                }
            }

            activeReceiver = receiver
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(installAction),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )

            val callbackIntent = Intent(installAction).apply {
                setPackage(context.packageName)
            }
            val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val sender = PendingIntent.getBroadcast(
                context,
                sessionId,
                callbackIntent,
                pendingFlags
            ).intentSender

            session.commit(sender)
            session.close()
            session = null
        } catch (t: Throwable) {
            runCatching { session?.abandon() }
            unregisterReceiverIfNeeded()
            val reason = if (t is OutOfMemoryError) {
                "Out of memory while preparing APK install session. Close background apps and retry."
            } else {
                t.message ?: "Unable to start PackageInstaller session."
            }
            _installStatus.value = InstallStatus.Failed(artifact.fileName, reason)
        }
    }

    fun launchInstalledApp(packageName: String): Boolean {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(launchIntent)
            true
        }.getOrDefault(false)
    }

    fun resetStatus() {
        _installStatus.value = InstallStatus.Idle
    }

    fun dispose() {
        unregisterReceiverIfNeeded()
    }

    private fun unregisterReceiverIfNeeded() {
        activeReceiver?.let { receiver ->
            runCatching { context.unregisterReceiver(receiver) }
        }
        activeReceiver = null
    }
}
