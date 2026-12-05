package com.zakir.chromefetch.download

import android.content.Context
import android.os.Environment
import cc.nanio.tug.core.engine.http.HttpDownloadEngine
import cc.nanio.tug.core.model.GlobalStats
import cc.nanio.tug.core.model.NewTask
import cc.nanio.tug.core.model.Settings
import cc.nanio.tug.core.model.TaskEvent
import cc.nanio.tug.core.model.TaskKind
import cc.nanio.tug.core.model.TaskView
import cc.nanio.tug.core.model.TugLog
import cc.nanio.tug.core.store.TaskManager
import cc.nanio.tug.core.store.sqlite.SqliteTaskStore
import com.zakir.chromefetch.config.DownloadRequest
import com.zakir.chromefetch.config.FetchConfig
import java.io.File
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface UiDownloadEvent {
  data class Completed(val taskId: Long, val name: String) : UiDownloadEvent

  data class Failed(val taskId: Long, val name: String, val message: String) : UiDownloadEvent
}

/**
 * Coordinates Tug's open-source [TaskManager] and [HttpDownloadEngine] with ChromeFetch's
 * Chrome-native request header persistence and public Downloads publishing.
 */
object TugRuntime {

  private val scope =
      CoroutineScope(
          SupervisorJob() +
              Dispatchers.Default +
              CoroutineExceptionHandler { _, t ->
                android.util.Log.e("ChromeFetchTug", "Uncaught runtime error", t)
              },
      )

  @Volatile private var initialized = false
  @Volatile private var bootstrapJob: Job? = null
  @Volatile private lateinit var appContext: Context
  @Volatile private lateinit var headerStore: ChromeHeaderStore
  @Volatile private lateinit var taskManager: TaskManager
  @Volatile private lateinit var stagingDir: File
  private val wifiOnlyFlow = MutableStateFlow(false)
  private val _uiEvents = MutableSharedFlow<UiDownloadEvent>(extraBufferCapacity = 64)

  val tasks: StateFlow<List<TaskView>>
    get() = taskManager.tasks

  val stats: StateFlow<GlobalStats>
    get() = taskManager.stats

  val events: SharedFlow<UiDownloadEvent>
    get() = _uiEvents.asSharedFlow()

  fun ensureInitialized(context: Context) {
    if (initialized) return
    synchronized(this) {
      if (initialized) return
      val appCtx = context.applicationContext
      appContext = appCtx
      TugLog.sink = { level, tag, msg, err ->
        when (level) {
          "E" -> android.util.Log.e(tag, msg, err)
          "W" -> android.util.Log.w(tag, msg, err)
          "I" -> android.util.Log.i(tag, msg)
          else -> android.util.Log.d(tag, msg)
        }
      }

      val dir =
          File(
                  appCtx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: appCtx.filesDir,
                  "tug_staging",
              )
              .apply { mkdirs() }
      stagingDir = dir

      val headers = ChromeHeaderStore(appCtx)
      headerStore = headers

      val config = FetchConfig.load(appCtx)
      wifiOnlyFlow.value = config.wifiOnly

      val transport = ChromeHeaderTransport(headers)
      val httpEngine = HttpDownloadEngine(scope = scope, transport = transport)
      val store = SqliteTaskStore(appCtx, "chromefetch_tug.db")
      val manager =
          TaskManager(
              store = store,
              engines = mapOf("http" to httpEngine),
              scope = scope,
              defaultDownloadDir = dir.absolutePath,
              initialSettings = config.toTugSettings(),
              deleter = ChromeFetchFileDeleter(appCtx, headers),
          )
      taskManager = manager

      NetworkPolicyController(appCtx, manager, wifiOnlyFlow, scope).start()

      scope.launch {
        manager.events.collect { event ->
          when (event) {
            is TaskEvent.Completed -> publishCompleted(event)
            is TaskEvent.Failed -> {
              val taskName =
                  manager.tasks.value.firstOrNull { it.id == event.id }?.name ?: "Download"
              _uiEvents.tryEmit(UiDownloadEvent.Failed(event.id, taskName, event.message))
            }
            else -> Unit
          }
        }
      }

      bootstrapJob =
          scope.launch {
            manager.bootstrap()
            withContext(Dispatchers.IO) { runCatching { OrphanFiles.clean(dir, manager.list()) } }
          }

      initialized = true
    }
  }

  fun enqueue(context: Context, request: DownloadRequest, threads: Int) {
    ensureInitialized(context)
    // Start foreground service before inserting the task: if Android 12+ background FGS rules
    // deny startForegroundService() from BridgeProvider, throwing here lets DownloaderRouter fall
    // back cleanly to QuickPickActivity in foreground instead of leaving a stranded task.
    DownloadService.start(context)
    headerStore.save(request)
    val safeName =
        request.fileName
            .replace('/', '_')
            .replace('\\', '_')
            .trim()
            .takeIf { it.isNotBlank() }
    scope.launch {
      bootstrapJob?.join()
      taskManager.add(
          NewTask(
              url = request.url,
              fileName = safeName,
              connections = threads.coerceIn(1, 32),
              kind = TaskKind.Http,
          ),
      )
    }
  }

  fun pause(context: Context, id: Long) {
    ensureInitialized(context)
    scope.launch {
      bootstrapJob?.join()
      taskManager.pause(id)
    }
  }

  fun resume(context: Context, id: Long) {
    ensureInitialized(context)
    runCatching { DownloadService.start(context) }
    scope.launch {
      bootstrapJob?.join()
      taskManager.resume(id)
    }
  }

  fun remove(context: Context, id: Long, deleteFiles: Boolean = true) {
    ensureInitialized(context)
    scope.launch {
      bootstrapJob?.join()
      taskManager.remove(id, deleteFiles)
    }
  }

  fun pauseAll(context: Context) {
    ensureInitialized(context)
    scope.launch {
      bootstrapJob?.join()
      taskManager.pauseAll()
    }
  }

  fun applyConfig(context: Context, config: FetchConfig) {
    ensureInitialized(context)
    wifiOnlyFlow.value = config.wifiOnly
    taskManager.applySettings(config.toTugSettings())
  }

  fun globalStats(): GlobalStats = taskManager.globalStats()

  fun openTask(context: Context, task: TaskView) {
    ensureInitialized(context)
    PublicDownloads.openTaskFile(context, task, headerStore.mimeFor(task.url))
  }

  private suspend fun publishCompleted(event: TaskEvent.Completed) {
    val task = taskManager.tasks.value.firstOrNull { it.id == event.id }
    val mimeHint = task?.let { headerStore.mimeFor(it.url) }.orEmpty()
    val source = File(event.path)
    val result =
        withContext(Dispatchers.IO) {
          PublicDownloads.publish(appContext, source, event.name, mimeHint)
        }
    when (result) {
      is PublishResult.Success -> {
        taskManager.markPublished(
            id = event.id,
            saveDir = result.location,
            fileName = result.fileName,
            displayName = result.fileName,
        )
        _uiEvents.tryEmit(UiDownloadEvent.Completed(event.id, result.fileName))
      }
      is PublishResult.Failure -> {
        taskManager.markPublishFailed(event.id, result.message)
        _uiEvents.tryEmit(UiDownloadEvent.Failed(event.id, event.name, result.message))
      }
    }
  }

  private fun FetchConfig.toTugSettings(): Settings =
      Settings(
          downloadDir = stagingDir.absolutePath,
          connectionsPerTask = threads.coerceIn(1, 32),
          maxConcurrentTasks = maxConcurrent.coerceIn(1, 6),
          globalDownloadLimitKib = speedLimitKib.takeIf { it > 0L },
          wifiOnly = wifiOnly,
          notifyOnComplete = true,
      )
}

fun formatSize(bytes: Long): String {
  if (bytes < 0L) return "?"
  if (bytes < 1024L) return "$bytes B"
  val kb = bytes / 1024.0
  if (kb < 1024.0) return String.format("%.1f KB", kb)
  val mb = kb / 1024.0
  if (mb < 1024.0) return String.format("%.1f MB", mb)
  return String.format("%.2f GB", mb / 1024.0)
}

fun formatSpeed(bps: Long): String = "${formatSize(bps.coerceAtLeast(0L))}/s"

fun formatEta(seconds: Long?): String {
  if (seconds == null || seconds <= 0L) return ""
  val h = seconds / 3600L
  val m = (seconds % 3600L) / 60L
  val s = seconds % 60L
  return when {
    h > 0L -> String.format("%dh %02dm", h, m)
    m > 0L -> String.format("%dm %02ds", m, s)
    else -> "${s}s"
  }
}
