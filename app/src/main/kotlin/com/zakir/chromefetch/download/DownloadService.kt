package com.zakir.chromefetch.download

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
import android.os.PowerManager
import cc.nanio.tug.core.model.GlobalStats
import cc.nanio.tug.core.model.TaskState
import cc.nanio.tug.core.model.TaskView
import com.zakir.chromefetch.R
import com.zakir.chromefetch.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Foreground service keeping Tug's multi-connection engine active during downloads, complete with
 * aggregate progress notifications, Pause All action, CPU wake lock, and Android 15 timeout guard.
 */
class DownloadService : Service() {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var lastNotifyMs = 0L
  private var foregroundStarted = false
  private var idleStopJob: Job? = null
  private var finishStopJob: Job? = null
  private var wakeLock: PowerManager.WakeLock? = null

  override fun onCreate() {
    super.onCreate()
    TugRuntime.ensureInitialized(this)
    createChannels()
    startAsForeground(buildProgressNotification("Preparing download…", 0, indeterminate = true, 0))
    observeRuntime()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_PAUSE_ALL) {
      TugRuntime.pauseAll(this)
      stopForegroundNow()
      return START_NOT_STICKY
    }
    return START_STICKY
  }

  override fun onTimeout(startId: Int) {
    TugRuntime.pauseAll(this)
    stopForegroundNow()
  }

  override fun onDestroy() {
    releaseWakeLock()
    scope.cancel()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  private fun observeRuntime() {
    scope.launch {
      TugRuntime.tasks.collect { list ->
        val active = list.filter { it.state.isActive }
        setWakeLock(active.isNotEmpty())
        if (active.isEmpty()) {
          scheduleIdleStop()
          return@collect
        }
        idleStopJob?.cancel()
        idleStopJob = null
        finishStopJob?.cancel()
        finishStopJob = null
        updateProgressNotification(active, TugRuntime.globalStats())
      }
    }

    scope.launch {
      TugRuntime.events.collect { event ->
        when (event) {
          is UiDownloadEvent.Completed -> {
            notifyFinished(event.taskId, "Download complete", event.name)
            scheduleFinishStop()
          }
          is UiDownloadEvent.Failed -> {
            notifyFinished(
                event.taskId, "Download failed: ${event.name}", event.message)
            scheduleFinishStop()
          }
        }
      }
    }
  }

  private fun updateProgressNotification(active: List<TaskView>, stats: GlobalStats) {
    val now = System.currentTimeMillis()
    if (now - lastNotifyMs < NOTIFY_INTERVAL_MS) return
    lastNotifyMs = now

    val totalKnown = active.sumOf { it.total ?: 0L }
    val downloaded = active.sumOf { it.downloaded }
    val indeterminate = totalKnown <= 0L || active.any { it.total == null }
    val percent =
        if (!indeterminate) ((downloaded * 100L) / totalKnown).toInt().coerceIn(0, 100) else 0
    val current = active.firstOrNull { it.state == TaskState.Downloading } ?: active.first()
    val summary =
        buildString {
          append(current.name)
          val total = current.total
          if (!indeterminate) {
            append(" • $percent%")
            if (total != null && total > 0L) {
              append(" (${formatSize(current.downloaded)}/${formatSize(total)})")
            }
          } else if (downloaded > 0L) {
            append(" • ${formatSize(downloaded)}")
          }
          if (stats.downloadBps > 0L) append(" • ${formatSpeed(stats.downloadBps)}")
          if (active.size > 1) append(" (+${active.size - 1})")
        }
    val notif = buildProgressNotification(summary, percent, indeterminate, active.size)
    startAsForeground(notif)
  }

  private fun buildProgressNotification(
      text: String,
      percent: Int,
      indeterminate: Boolean,
      activeCount: Int,
  ): Notification {
    val openApp =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    val builder =
        Notification.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_notif_download)
            .setContentTitle("ChromeFetch (Tug Engine)")
            .setContentText(text)
            .setContentIntent(openApp)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, percent, indeterminate)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
    }
    if (activeCount > 0) {
      val pauseIntent =
          PendingIntent.getService(
              this,
              1,
              Intent(this, DownloadService::class.java).setAction(ACTION_PAUSE_ALL),
              PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
          )
      @Suppress("DEPRECATION")
      builder.addAction(0, "Pause all", pauseIntent)
    }
    return builder.build()
  }

  private fun notifyFinished(taskId: Long, title: String, text: String) {
    val openApp =
        PendingIntent.getActivity(
            this,
            taskId.toInt(),
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    val notif =
        Notification.Builder(this, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_notif_download)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .build()
    runCatching {
      getSystemService(NotificationManager::class.java).notify((taskId.toInt() % 5000) + 100, notif)
    }
  }

  private fun scheduleIdleStop() {
    if (idleStopJob?.isActive == true) return
    idleStopJob =
        scope.launch {
          delay(IDLE_STOP_MS)
          if (TugRuntime.tasks.value.none { it.state.isActive }) {
            stopForegroundNow()
          }
        }
  }

  private fun scheduleFinishStop() {
    finishStopJob?.cancel()
    finishStopJob =
        scope.launch {
          delay(FINISH_STOP_MS)
          if (TugRuntime.tasks.value.none { it.state.isActive }) {
            stopForegroundNow()
          }
        }
  }

  private fun startAsForeground(notification: Notification) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(
          PROGRESS_NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    } else {
      startForeground(PROGRESS_NOTIF_ID, notification)
    }
    foregroundStarted = true
  }

  private fun stopForegroundNow() {
    releaseWakeLock()
    if (foregroundStarted) {
      stopForeground(STOP_FOREGROUND_REMOVE)
      foregroundStarted = false
    }
    stopSelf()
  }

  private fun setWakeLock(active: Boolean) {
    if (active) {
      if (wakeLock?.isHeld == true) return
      val pm = applicationContext.getSystemService(PowerManager::class.java) ?: return
      wakeLock =
          pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ChromeFetch:download").apply {
            setReferenceCounted(false)
            acquire(60L * 60L * 1000L)
          }
    } else {
      releaseWakeLock()
    }
  }

  private fun releaseWakeLock() {
    wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
    wakeLock = null
  }

  private fun createChannels() {
    val nm = getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(
        NotificationChannel(
                CHANNEL_PROGRESS, "Active Downloads", NotificationManager.IMPORTANCE_DEFAULT)
            .apply {
              setShowBadge(false)
              setSound(null, null)
              enableVibration(false)
            })
    nm.createNotificationChannel(
        NotificationChannel(
            CHANNEL_DONE, "Completed Downloads", NotificationManager.IMPORTANCE_DEFAULT))
  }

  companion object {
    private const val ACTION_PAUSE_ALL = "com.zakir.chromefetch.PAUSE_ALL"
    private const val CHANNEL_PROGRESS = "chromefetch_progress_v2"
    private const val CHANNEL_DONE = "chromefetch_done"
    private const val PROGRESS_NOTIF_ID = 1001
    private const val NOTIFY_INTERVAL_MS = 850L
    private const val IDLE_STOP_MS = 3_000L
    private const val FINISH_STOP_MS = 500L

    fun start(context: Context) {
      val intent = Intent(context, DownloadService::class.java)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.startForegroundService(intent)
      } else {
        context.startService(intent)
      }
    }
  }
}
