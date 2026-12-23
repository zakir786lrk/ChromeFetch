package com.zakir.chromefetch.config

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build

data class DownloaderApp(
    val packageName: String,
    val label: String,
    val isKnownDownloader: Boolean,
)

object TargetDiscovery {

  private val KNOWN_DOWNLOADERS =
      mapOf(
          "com.misterdownloadmanager.android" to "Mister Download Manager",
          "cc.nanio.tug" to "Tug Downloader (Open Source)",
          "com.tachibana.downloader" to "Download Navi (Open Source)",
          "idm.internet.download.manager" to "1DM",
          "idm.internet.download.manager.plus" to "1DM+",
          "idm.internet.download.manager.adm.lite" to "1DM Lite",
          "com.dv.adm" to "ADM",
          "com.dv.adm.pay" to "ADM Pro",
          "com.gianlu.aria2app" to "Aria2App",
          "com.junkfood.seal" to "Seal",
      )

  private val EXCLUDED_PACKAGES =
      setOf(
          DownloaderRouter.MODULE_PACKAGE,
          "com.android.chrome",
          "com.chrome.beta",
          "com.chrome.dev",
          "com.chrome.canary",
          "com.brave.browser",
          "com.vivaldi.browser",
          "org.bromite.bromite",
          "org.cromite.cromite",
          "org.chromium.chrome",
      )

  fun discoverApps(context: Context): List<DownloaderApp> {
    val pm = context.packageManager
    val found = linkedMapOf<String, DownloaderApp>()

    // 1. Check known downloaders directly so apps without generic http VIEW filters still show up.
    for ((pkg, hint) in KNOWN_DOWNLOADERS) {
      val info =
          runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                  pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
                } else {
                  @Suppress("DEPRECATION") pm.getApplicationInfo(pkg, 0)
                }
              }
              .getOrNull()
      if (info != null) {
        val label = runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(hint)
        found[pkg] = DownloaderApp(pkg, label, isKnownDownloader = true)
      }
    }

    // 2. Discover any other installed app accepting http/https VIEW intents.
    val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/file.zip"))
    val resolved =
        runCatching {
              if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    probe, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
              } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(probe, PackageManager.MATCH_ALL)
              }
            }
            .getOrDefault(emptyList())

    for (ri in resolved) {
      val pkg = ri.activityInfo?.packageName ?: continue
      if (pkg in EXCLUDED_PACKAGES || found.containsKey(pkg)) continue
      val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
      found[pkg] = DownloaderApp(pkg, label, isKnownDownloader = false)
    }

    return found.values.sortedWith(
        compareByDescending<DownloaderApp> { it.isKnownDownloader }
            .thenBy { it.label.lowercase() })
  }
}
