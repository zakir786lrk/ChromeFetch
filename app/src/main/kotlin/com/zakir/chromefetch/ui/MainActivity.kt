package com.zakir.chromefetch.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.nanio.tug.core.model.GlobalStats
import cc.nanio.tug.core.model.TaskState
import cc.nanio.tug.core.model.TaskView
import com.zakir.chromefetch.BuildConfig
import com.zakir.chromefetch.config.DownloadRequest
import com.zakir.chromefetch.config.FetchConfig
import com.zakir.chromefetch.config.TargetDiscovery
import com.zakir.chromefetch.download.TugRuntime
import com.zakir.chromefetch.download.formatEta
import com.zakir.chromefetch.download.formatSize
import com.zakir.chromefetch.download.formatSpeed
import com.zakir.chromefetch.provider.ScopedAppsStore
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    TugRuntime.ensureInitialized(this)
    requestPermissionsIfNeeded()
    setContent {
      val dark = isSystemInDarkTheme()
      val scheme =
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
          } else {
            if (dark) darkColorScheme() else lightColorScheme()
          }
      MaterialTheme(colorScheme = scheme) { ChromeFetchHome() }
    }
  }

  private fun requestPermissionsIfNeeded() {
    val perms = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) {
      perms.add(Manifest.permission.POST_NOTIFICATIONS)
    }
    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
        checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED) {
      perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }
    if (perms.isNotEmpty()) {
      requestPermissions(perms.toTypedArray(), 1)
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChromeFetchHome() {
  val context = LocalContext.current
  var tab by rememberSaveable { mutableIntStateOf(0) }
  var config by remember { mutableStateOf(FetchConfig.load(context)) }
  var showAddDialog by remember { mutableStateOf(false) }
  val tasks by TugRuntime.tasks.collectAsState()
  val stats by TugRuntime.stats.collectAsState()

  fun updateConfig(updated: FetchConfig) {
    config = updated
    FetchConfig.save(context, updated)
    TugRuntime.applyConfig(context, updated)
  }

  Scaffold(
      topBar = {
        TopAppBar(
            title = {
              Column {
                Text("ChromeFetch", fontWeight = FontWeight.SemiBold)
                Text(
                    text =
                        if (config.enabled) "Active • ${targetSummary(context, config.target)}"
                        else "Routing paused",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            },
        )
      },
      bottomBar = {
        NavigationBar {
          NavigationBarItem(
              selected = tab == 0,
              onClick = { tab = 0 },
              icon = { Icon(Icons.Default.List, contentDescription = null) },
              label = { Text("Downloads (${tasks.size})") },
          )
          NavigationBarItem(
              selected = tab == 1,
              onClick = { tab = 1 },
              icon = { Icon(Icons.Default.Settings, contentDescription = null) },
              label = { Text("Targets & Rules") },
          )
        }
      },
      floatingActionButton = {
        if (tab == 0) {
          FloatingActionButton(onClick = { showAddDialog = true }) {
            Icon(Icons.Default.Add, contentDescription = "Add download URL")
          }
        }
      },
  ) { padding ->
    if (tab == 0) {
      DownloadsTab(
          modifier = Modifier.padding(padding),
          tasks = tasks,
          stats = stats,
          onPause = { TugRuntime.pause(context, it.id) },
          onResume = { TugRuntime.resume(context, it.id) },
          onDelete = { TugRuntime.remove(context, it.id, deleteFiles = true) },
          onOpen = { TugRuntime.openTask(context, it) },
          onCopyUrl = { copyUrl(context, it.url) },
      )
    } else {
      TargetsAndRulesTab(
          modifier = Modifier.padding(padding),
          config = config,
          onConfigChange = ::updateConfig,
      )
    }
  }

  if (showAddDialog) {
    AddUrlDialog(
        onDismiss = { showAddDialog = false },
        onDownload = { url, name ->
          TugRuntime.enqueue(
              context,
              DownloadRequest(
                  url = url,
                  fileName = name,
                  mimeType = "",
                  referrer = "",
                  userAgent = "",
                  cookie = "",
                  totalBytes = -1L,
                  sourcePackage = context.packageName,
              ),
              config.threads,
          )
          showAddDialog = false
        },
    )
  }
}

@Composable
private fun DownloadsTab(
    modifier: Modifier,
    tasks: List<TaskView>,
    stats: GlobalStats,
    onPause: (TaskView) -> Unit,
    onResume: (TaskView) -> Unit,
    onDelete: (TaskView) -> Unit,
    onOpen: (TaskView) -> Unit,
    onCopyUrl: (TaskView) -> Unit,
) {
  if (tasks.isEmpty()) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
      Column(
          horizontalAlignment = Alignment.CenterHorizontally,
          modifier = Modifier.padding(32.dp),
      ) {
        Text("No downloads yet", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            "Enable ChromeFetch in LSPosed for Google Chrome, or tap + to test a direct URL with the built-in Tug engine.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
    return
  }

  LazyColumn(
      modifier = modifier.fillMaxSize().padding(horizontal = 12.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    item { Spacer(modifier = Modifier.height(4.dp)) }

    if (stats.activeTasks > 0) {
      item {
        Card(modifier = Modifier.fillMaxWidth()) {
          Row(
              modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
                "${stats.activeTasks} active • ${stats.completedTasks} done",
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                formatSpeed(stats.downloadBps),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
          }
        }
      }
    }

    items(tasks, key = { it.id }) { task ->
      DownloadCard(
          task = task,
          onPause = { onPause(task) },
          onResume = { onResume(task) },
          onDelete = { onDelete(task) },
          onOpen = { onOpen(task) },
          onCopyUrl = { onCopyUrl(task) },
      )
    }
    item { Spacer(modifier = Modifier.height(72.dp)) }
  }
}

@Composable
private fun DownloadCard(
    task: TaskView,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onDelete: () -> Unit,
    onOpen: () -> Unit,
    onCopyUrl: () -> Unit,
) {
  Card(modifier = Modifier.fillMaxWidth()) {
    Column(modifier = Modifier.padding(14.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
              task.fileName ?: task.name,
              style = MaterialTheme.typography.titleSmall,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
          )
          Text(
              text =
                  buildString {
                    append(task.state.name)
                    if (task.connections > 1) append(" • ${task.connections}t")
                    val total = task.total
                    if (task.downloaded > 0L || (total != null && total > 0L)) {
                      append(" • ${formatSize(task.downloaded)}")
                      if (total != null && total > 0L) append(" / ${formatSize(total)}")
                    }
                    if (task.state == TaskState.Downloading && task.downloadBps > 0L) {
                      append(" • ${formatSpeed(task.downloadBps)}")
                      val eta = formatEta(task.etaSecs)
                      if (eta.isNotEmpty()) append(" ($eta)")
                    }
                  },
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        IconButton(onClick = onDelete) {
          Icon(Icons.Default.Delete, contentDescription = "Delete")
        }
      }

      if (task.state.isActive || task.state == TaskState.Paused) {
        Spacer(modifier = Modifier.height(8.dp))
        val total = task.total
        if (total != null && total > 0L) {
          LinearProgressIndicator(progress = { task.progress }, modifier = Modifier.fillMaxWidth())
        } else {
          LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
      }

      val errorMsg = task.error
      if (!errorMsg.isNullOrBlank() &&
          (task.state == TaskState.Failed || task.state == TaskState.Paused || task.state == TaskState.Completed)) {
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            errorMsg,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
      }

      Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.End,
      ) {
        TextButton(onClick = onCopyUrl) { Text("Copy URL") }
        when (task.state) {
          TaskState.Queued, TaskState.FetchingMetadata, TaskState.Downloading, TaskState.Seeding -> {
            TextButton(onClick = onPause) { Text("Pause") }
          }
          TaskState.Paused, TaskState.Failed -> {
            TextButton(onClick = onResume) {
              Text(if (task.state == TaskState.Failed) "Retry" else "Resume")
            }
          }
          TaskState.Completed -> {
            TextButton(onClick = onOpen) { Text("Open") }
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TargetsAndRulesTab(
    modifier: Modifier,
    config: FetchConfig,
    onConfigChange: (FetchConfig) -> Unit,
) {
  val context = LocalContext.current
  var refreshTick by remember { mutableIntStateOf(0) }
  val installedApps = remember(refreshTick) { TargetDiscovery.discoverApps(context) }

  LazyColumn(
      modifier = modifier.fillMaxSize().padding(horizontal = 14.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    item { Spacer(modifier = Modifier.height(4.dp)) }

    item {
      Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
              Text("Route Chrome downloads", style = MaterialTheme.typography.titleMedium)
              Text(
                  "Intercept downloads in Chrome and hand them off automatically",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
                checked = config.enabled,
                onCheckedChange = { onConfigChange(config.copy(enabled = it)) },
            )
          }
          HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
          Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
              Text("Cancel in Chrome after handoff", style = MaterialTheme.typography.titleSmall)
              Text(
                  "Prevents duplicate downloads inside Chrome",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
                checked = config.cancelChromeDownload,
                onCheckedChange = { onConfigChange(config.copy(cancelChromeDownload = it)) },
            )
          }
          val ignoringBattery =
              remember(refreshTick) {
                context
                    .getSystemService(PowerManager::class.java)
                    ?.isIgnoringBatteryOptimizations(context.packageName) == true
              }
          HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
          Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
              Text("Background readiness", style = MaterialTheme.typography.titleSmall)
              Text(
                  if (ignoringBattery) "Unrestricted background allowed"
                  else "Battery optimization can pause Chrome handoffs",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            TextButton(
                onClick = {
                  val intent =
                      if (!ignoringBattery) {
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}"),
                        )
                      } else {
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                          data = Uri.parse("package:${context.packageName}")
                        }
                      }
                  runCatching { context.startActivity(intent) }
                  refreshTick++
                },
            ) {
              Text(if (ignoringBattery) "Settings" else "Allow")
            }
          }
          val scopedApps = remember(refreshTick) { ScopedAppsStore.list(context) }
          HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
          Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
              Text("Route app DownloadManager (Safe)", style = MaterialTheme.typography.titleSmall)
              Text(
                  "Intercepts DownloadManager.enqueue() in apps checked in LSPosed; skips Play Store, system apps, and /Android/data/",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
                checked = config.interceptDownloadManager,
                onCheckedChange = {
                  onConfigChange(config.copy(interceptDownloadManager = it))
                },
            )
          }
          if (config.interceptDownloadManager && scopedApps.isNotEmpty()) {
            Spacer(modifier = Modifier.height(6.dp))
            scopedApps.forEach { app ->
              val enabledForApp = app.packageName !in config.disabledDmPackages
              Row(
                  modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                  verticalAlignment = Alignment.CenterVertically,
              ) {
                Column(modifier = Modifier.weight(1f)) {
                  Text(app.label, style = MaterialTheme.typography.bodyMedium)
                  Text(
                      app.packageName,
                      style = MaterialTheme.typography.labelSmall,
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
                Switch(
                    checked = enabledForApp,
                    onCheckedChange = { checked ->
                      val next = config.disabledDmPackages.toMutableSet()
                      if (checked) next.remove(app.packageName) else next.add(app.packageName)
                      onConfigChange(config.copy(disabledDmPackages = next))
                    },
                )
              }
            }
          }
        }
      }
    }

    item {
      Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
          Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Text("Target Downloader", style = MaterialTheme.typography.titleMedium)
              Text(
                  "Switch Chrome's active download target anytime",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            IconButton(onClick = { refreshTick++ }) {
              Icon(Icons.Default.Refresh, contentDescription = "Refresh targets")
            }
          }
          Spacer(modifier = Modifier.height(6.dp))

          TargetOptionRow(
              title = "ChromeFetch Built-in (Tug Engine)",
              subtitle =
                  "${config.threads} connections • Chrome Cookies/UA/Referer • Range resume",
              selected = config.target == FetchConfig.TARGET_BUILTIN,
              onSelect = { onConfigChange(config.copy(target = FetchConfig.TARGET_BUILTIN)) },
          )
          TargetOptionRow(
              title = "Ask every time (Quick Picker)",
              subtitle = "Show a popup switcher per Chrome download",
              selected = config.target == FetchConfig.TARGET_ASK,
              onSelect = { onConfigChange(config.copy(target = FetchConfig.TARGET_ASK)) },
          )
          TargetOptionRow(
              title = "Android System Chooser",
              subtitle = "Open Android's intent chooser",
              selected = config.target == FetchConfig.TARGET_CHOOSER,
              onSelect = { onConfigChange(config.copy(target = FetchConfig.TARGET_CHOOSER)) },
          )

          if (installedApps.isNotEmpty()) {
            HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
            Text(
                "Installed Downloader Apps",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(vertical = 4.dp),
            )
            installedApps.forEach { app ->
              val value = FetchConfig.targetForPackage(app.packageName)
              TargetOptionRow(
                  title = app.label,
                  subtitle = app.packageName,
                  selected = config.target == value,
                  onSelect = { onConfigChange(config.copy(target = value)) },
              )
            }
          }
        }
      }
    }

    item {
      Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
          Text(
              "Tug Engine Connections: ${config.threads}",
              style = MaterialTheme.typography.titleSmall,
          )
          Slider(
              value = config.threads.toFloat(),
              onValueChange = { onConfigChange(config.copy(threads = it.roundToInt().coerceIn(1, 32))) },
              valueRange = 1f..32f,
              steps = 30,
          )
          Spacer(modifier = Modifier.height(6.dp))
          Text(
              "Max concurrent downloads: ${config.maxConcurrent}",
              style = MaterialTheme.typography.titleSmall,
          )
          Spacer(modifier = Modifier.height(4.dp))
          FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(1, 2, 3, 4, 6).forEach { count ->
              FilterChip(
                  selected = config.maxConcurrent == count,
                  onClick = { onConfigChange(config.copy(maxConcurrent = count)) },
                  label = { Text("$count") },
              )
            }
          }

          Spacer(modifier = Modifier.height(8.dp))
          Text("Global speed limit", style = MaterialTheme.typography.titleSmall)
          Spacer(modifier = Modifier.height(4.dp))
          FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                    0L to "Unlimited",
                    512L to "512 KB/s",
                    1024L to "1 MB/s",
                    5120L to "5 MB/s",
                    10240L to "10 MB/s",
                )
                .forEach { (kib, label) ->
                  FilterChip(
                      selected = config.speedLimitKib == kib,
                      onClick = { onConfigChange(config.copy(speedLimitKib = kib)) },
                      label = { Text(label) },
                  )
                }
          }

          Spacer(modifier = Modifier.height(8.dp))
          Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
              Text("Wi-Fi only", style = MaterialTheme.typography.titleSmall)
              Text(
                  "Auto-pause built-in downloads on cellular data",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(
                checked = config.wifiOnly,
                onCheckedChange = { onConfigChange(config.copy(wifiOnly = it)) },
            )
          }

          HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
          Text("Minimum size to route", style = MaterialTheme.typography.titleSmall)
          Spacer(modifier = Modifier.height(6.dp))
          FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(0 to "All", 1 to "1 MB+", 5 to "5 MB+", 10 to "10 MB+", 25 to "25 MB+")
                .forEach { (mb, label) ->
                  FilterChip(
                      selected = config.minSizeMb == mb,
                      onClick = { onConfigChange(config.copy(minSizeMb = mb)) },
                      label = { Text(label) },
                      leadingIcon =
                          if (config.minSizeMb == mb) {
                            { Icon(Icons.Default.Check, contentDescription = null) }
                          } else null,
                  )
                }
          }
        }
      }
    }

    item {
      Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
          Text("ChromeFetch v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.titleSmall)
          Text(
              "libxposed API 102 • Powered by Tug-Android engine (cc.nanio:tug-* Apache-2.0) • ${BuildConfig.APPLICATION_ID}",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    }

    item { Spacer(modifier = Modifier.height(16.dp)) }
  }
}

@Composable
private fun TargetOptionRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
  Row(
      modifier = Modifier.fillMaxWidth().clickable(onClick = onSelect).padding(vertical = 6.dp),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    RadioButton(selected = selected, onClick = onSelect)
    Spacer(modifier = Modifier.width(6.dp))
    Column(modifier = Modifier.weight(1f)) {
      Text(title, style = MaterialTheme.typography.bodyMedium)
      Text(
          subtitle,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
private fun AddUrlDialog(onDismiss: () -> Unit, onDownload: (String, String) -> Unit) {
  var url by remember { mutableStateOf("") }
  var name by remember { mutableStateOf("") }
  AlertDialog(
      onDismissRequest = onDismiss,
      title = { Text("New Download") },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          OutlinedTextField(
              value = url,
              onValueChange = { url = it },
              label = { Text("URL (http/https)") },
              singleLine = true,
          )
          OutlinedTextField(
              value = name,
              onValueChange = { name = it },
              label = { Text("Filename (optional)") },
              singleLine = true,
          )
        }
      },
      confirmButton = {
        TextButton(
            enabled =
                url.trim().startsWith("http://", true) ||
                    url.trim().startsWith("https://", true),
            onClick = { onDownload(url.trim(), name.trim()) },
        ) {
          Text("Download")
        }
      },
      dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
  )
}

private fun targetSummary(context: Context, target: String): String =
    when (target) {
      FetchConfig.TARGET_BUILTIN -> "Built-in Tug Engine"
      FetchConfig.TARGET_ASK -> "Ask every time"
      FetchConfig.TARGET_CHOOSER -> "System Chooser"
      else -> {
        val pkg = FetchConfig.packageFromTarget(target) ?: target
        runCatching {
              val pm = context.packageManager
              pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            }
            .getOrDefault(pkg)
      }
    }

private fun copyUrl(context: Context, url: String) {
  val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
  cm.setPrimaryClip(ClipData.newPlainText("Download URL", url))
  Toast.makeText(context, "URL copied", Toast.LENGTH_SHORT).show()
}
