package com.zakir.chromefetch.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zakir.chromefetch.config.DownloadRequest
import com.zakir.chromefetch.config.DownloaderRouter
import com.zakir.chromefetch.config.FetchConfig
import com.zakir.chromefetch.config.TargetDiscovery
import com.zakir.chromefetch.download.TugRuntime
import com.zakir.chromefetch.download.formatSize

class QuickPickActivity : ComponentActivity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val request = DownloadRequest.fromBundle(intent.extras)
    if (request == null) {
      finish()
      return
    }
    val autoBuiltin = intent.getBooleanExtra("auto_builtin", false)
    val config = FetchConfig.load(this)
    if (autoBuiltin) {
      val threads = intent.getIntExtra("threads", config.threads)
      TugRuntime.enqueue(this, request, threads)
      finish()
      return
    }

    setContent {
      val dark = isSystemInDarkTheme()
      val scheme =
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
          } else {
            if (dark) darkColorScheme() else lightColorScheme()
          }
      val apps = remember { TargetDiscovery.discoverApps(this) }

      MaterialTheme(colorScheme = scheme) {
        Surface(
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        ) {
          Column(
              modifier = Modifier.padding(18.dp).verticalScroll(rememberScrollState()),
              verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Text(
                "Route Download",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                request.fileName.ifBlank { request.url },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                buildString {
                  if (request.totalBytes > 0) append("${formatSize(request.totalBytes)} • ")
                  append(request.url)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            Button(
                onClick = {
                  TugRuntime.enqueue(this@QuickPickActivity, request, config.threads)
                  finish()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
              Text("ChromeFetch (Tug Engine • ${config.threads} threads)")
            }

            if (apps.isNotEmpty()) {
              HorizontalDivider()
              apps.forEach { app ->
                Card(
                    modifier =
                        Modifier.fillMaxWidth().clickable {
                          DownloaderRouter.launchExternalPackage(
                              this@QuickPickActivity, app.packageName, request)
                          finish()
                        },
                ) {
                  Column(modifier = Modifier.padding(12.dp)) {
                    Text(app.label, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        app.packageName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                  }
                }
              }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              OutlinedButton(
                  onClick = {
                    DownloaderRouter.launchExternalChooser(this@QuickPickActivity, request)
                    finish()
                  },
                  modifier = Modifier.weight(1f),
              ) {
                Text("Chooser")
              }
              OutlinedButton(
                  onClick = {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Download URL", request.url))
                    Toast.makeText(this@QuickPickActivity, "URL copied", Toast.LENGTH_SHORT).show()
                    finish()
                  },
                  modifier = Modifier.weight(1f),
              ) {
                Text("Copy URL")
              }
            }
            Spacer(modifier = Modifier.height(2.dp))
            TextButton(onClick = { finish() }, modifier = Modifier.fillMaxWidth()) {
              Text("Cancel")
            }
          }
        }
      }
    }
  }
}
