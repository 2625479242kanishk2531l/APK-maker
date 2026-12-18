package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.history.BuildHistoryEntity
import com.example.data.history.BuildHistoryRepository
import com.example.data.history.Zip2ApkDatabase
import com.example.engine.build.BuildProgressEvent
import com.example.engine.build.BuildRequest
import com.example.engine.build.BuildResult
import com.example.engine.build.BuildStage
import com.example.engine.build.KeystoreConfig
import com.example.engine.build.LocalBuildEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ActiveBuildSnapshot(
  val isRunning: Boolean = false,
  val projectName: String = "",
  val variantName: String = "",
  val currentStage: BuildStage = BuildStage.EXTRACT_INSPECT,
  val stageIndex: Int = 0,
  val totalStages: Int = BuildStage.entries.size,
  val fraction: Float = 0f,
  val statusMessage: String = "",
  val logs: List<String> = emptyList(),
  val lastResult: BuildResult? = null,
)

/**
 * Process-scoped coordinator allowing both UI ViewModel and BuildForegroundService
 * to drive, observe, and cancel builds reliably even when the Activity is backgrounded.
 */
object BuildCoordinator {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var activeJob: Job? = null
  private var pendingRequest: BuildRequest? = null

  private val _snapshot = MutableStateFlow(ActiveBuildSnapshot())
  val snapshot: StateFlow<ActiveBuildSnapshot> = _snapshot.asStateFlow()

  fun startBackgroundBuild(context: Context, request: BuildRequest) {
    activeJob?.cancel()
    pendingRequest = request
    _snapshot.value =
      ActiveBuildSnapshot(
        isRunning = true,
        projectName = request.projectName,
        variantName = request.selectedVariant,
        currentStage = BuildStage.EXTRACT_INSPECT,
        stageIndex = 1,
        fraction = 0.05f,
        statusMessage = "Starting build service...",
        logs = listOf("Queued build for ${request.projectName} (${request.selectedVariant})"),
        lastResult = null,
      )

    val intent =
      Intent(context, BuildForegroundService::class.java).apply {
        action = BuildForegroundService.ACTION_START_BUILD
      }
    runCatching { ContextCompat.startForegroundService(context, intent) }
      .onFailure {
        // Fallback for Robolectric/background-restricted environments
        executePendingBuild(context.applicationContext, onProgressNotification = { _, _, _ -> }, onDone = {})
      }
  }

  internal fun executePendingBuild(
    appContext: Context,
    onProgressNotification: (Int, Int, String) -> Unit,
    onDone: (BuildResult) -> Unit,
  ) {
    val req = pendingRequest ?: return
    val engine = LocalBuildEngine(appContext)
    val repo = BuildHistoryRepository(Zip2ApkDatabase.getInstance(appContext).buildHistoryDao())

    activeJob?.cancel()
    activeJob =
      scope.launch {
        val logBuffer = mutableListOf<String>()
        val result =
          engine.runBuild(req) { ev: BuildProgressEvent ->
            logBuffer.add(ev.logLine)
            _snapshot.value =
              _snapshot.value.copy(
                isRunning = true,
                currentStage = ev.stage,
                stageIndex = ev.stageIndex,
                totalStages = ev.totalStages,
                fraction = ev.fraction,
                statusMessage = ev.message,
                logs = logBuffer.toList(),
              )
            onProgressNotification(ev.stageIndex, ev.totalStages, "${ev.stage.title}: ${ev.message}")
          }

        val entity =
          when (result) {
            is BuildResult.Success ->
              BuildHistoryEntity(
                projectName = result.projectName,
                applicationId = result.applicationId,
                variantName = result.variantName,
                status = "SUCCESS",
                apkFilePath = result.signedApkFile.absolutePath,
                outputBundlePath = result.outputBundleZip.absolutePath,
                apkSizeBytes = result.apkSizeBytes,
                durationMs = result.durationMs,
                r8Enabled = req.r8ShrinkEnabled && req.buildType.id == "release",
                kspEnabled = req.kspEnabled,
                customKeystoreUsed = req.keystoreConfig is KeystoreConfig.CustomKeystore,
                modulesCount = result.modulesBuilt,
                signatureScheme = result.signatureScheme,
                errorMessage = null,
                logSummary = result.logs.takeLast(16).joinToString("\n"),
              )
            is BuildResult.Failed ->
              BuildHistoryEntity(
                projectName = result.projectName,
                applicationId = "",
                variantName = result.variantName,
                status = "FAILED",
                apkFilePath = null,
                outputBundlePath = null,
                apkSizeBytes = 0L,
                durationMs = result.durationMs,
                r8Enabled = req.r8ShrinkEnabled && req.buildType.id == "release",
                kspEnabled = req.kspEnabled,
                customKeystoreUsed = req.keystoreConfig is KeystoreConfig.CustomKeystore,
                modulesCount = 0,
                signatureScheme = "N/A",
                errorMessage = result.errorMessage,
                logSummary = result.logs.takeLast(16).joinToString("\n"),
              )
            is BuildResult.Cancelled ->
              BuildHistoryEntity(
                projectName = result.projectName,
                applicationId = "",
                variantName = result.variantName,
                status = "CANCELLED",
                apkFilePath = null,
                outputBundlePath = null,
                apkSizeBytes = 0L,
                durationMs = result.durationMs,
                r8Enabled = req.r8ShrinkEnabled && req.buildType.id == "release",
                kspEnabled = req.kspEnabled,
                customKeystoreUsed = req.keystoreConfig is KeystoreConfig.CustomKeystore,
                modulesCount = 0,
                signatureScheme = "N/A",
                errorMessage = "Cancelled at ${result.cancelledAtStage.title}",
                logSummary = result.logs.takeLast(16).joinToString("\n"),
              )
          }

        runCatching { repo.record(entity) }

        _snapshot.value =
          _snapshot.value.copy(
            isRunning = false,
            fraction = if (result is BuildResult.Success) 1f else _snapshot.value.fraction,
            statusMessage =
              when (result) {
                is BuildResult.Success -> "APK Ready: ${result.signedApkFile.name}"
                is BuildResult.Failed -> "Failed: ${result.errorMessage}"
                is BuildResult.Cancelled -> "Build Cancelled"
              },
            logs =
              when (result) {
                is BuildResult.Success -> result.logs
                is BuildResult.Failed -> result.logs
                is BuildResult.Cancelled -> result.logs
              },
            lastResult = result,
          )
        onDone(result)
      }
  }

  fun cancelBuild() {
    activeJob?.cancel()
  }

  fun clearLastResult() {
    _snapshot.value = _snapshot.value.copy(lastResult = null)
  }
}

class BuildForegroundService : Service() {

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    ensureChannel()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_CANCEL_BUILD -> {
        BuildCoordinator.cancelBuild()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        return START_NOT_STICKY
      }
      ACTION_START_BUILD, null -> {
        val initialNotif = buildProgressNotification(1, BuildStage.entries.size, "Initializing APK build...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          startForeground(
            NOTIFICATION_ID,
            initialNotif,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
          )
        } else {
          startForeground(NOTIFICATION_ID, initialNotif)
        }
        BuildCoordinator.executePendingBuild(
          appContext = applicationContext,
          onProgressNotification = { step, total, msg ->
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, buildProgressNotification(step, total, msg))
          },
          onDone = { result ->
            val nm = getSystemService(NotificationManager::class.java)
            val finalTitle =
              when (result) {
                is BuildResult.Success -> "APK Built: ${result.signedApkFile.name}"
                is BuildResult.Failed -> "APK Build Failed"
                is BuildResult.Cancelled -> "APK Build Cancelled"
              }
            val finalBody =
              when (result) {
                is BuildResult.Success ->
                  "${result.apkSizeBytes / 1024} KB • ${result.signatureScheme} signed"
                is BuildResult.Failed -> result.errorMessage.take(120)
                is BuildResult.Cancelled -> "Cancelled by user"
              }
            stopForeground(STOP_FOREGROUND_DETACH)
            nm?.notify(NOTIFICATION_ID, buildFinishedNotification(finalTitle, finalBody))
            stopSelf()
          },
        )
      }
    }
    return START_NOT_STICKY
  }

  private fun ensureChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = getSystemService(NotificationManager::class.java)
      val channel =
        NotificationChannel(
          CHANNEL_ID,
          "ZIP2APK Background Builds",
          NotificationManager.IMPORTANCE_LOW,
        ).apply {
          description = "Shows live 11-stage APK build progress and allows cancelling"
        }
      nm?.createNotificationChannel(channel)
    }
  }

  private fun buildProgressNotification(step: Int, total: Int, content: String): Notification {
    val openAppIntent =
      PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )
    val cancelIntent =
      PendingIntent.getService(
        this,
        1,
        Intent(this, BuildForegroundService::class.java).apply { action = ACTION_CANCEL_BUILD },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle("Building APK ($step/$total)")
      .setContentText(content)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setProgress(total, step, false)
      .setContentIntent(openAppIntent)
      .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelIntent)
      .build()
  }

  private fun buildFinishedNotification(title: String, body: String): Notification {
    val openAppIntent =
      PendingIntent.getActivity(
        this,
        2,
        Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )
    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle(title)
      .setContentText(body)
      .setAutoCancel(true)
      .setContentIntent(openAppIntent)
      .build()
  }

  companion object {
    const val CHANNEL_ID = "zip2apk_build_channel"
    const val NOTIFICATION_ID = 4102
    const val ACTION_START_BUILD = "com.example.action.START_BUILD"
    const val ACTION_CANCEL_BUILD = "com.example.action.CANCEL_BUILD"
  }
}
