package com.zakir.chromefetch.config

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.zakir.chromefetch.hook.XposedApi

object DownloaderRouter {
  const val MODULE_PACKAGE = "com.zakir.chromefetch"
  const val AUTHORITY = "content://$MODULE_PACKAGE.bridge"
  const val MDM_PACKAGE = "com.misterdownloadmanager.android"
  private const val MDM_DOWNLOAD_ALIAS_SUFFIX = ".DownloadLink"
  private const val QUICK_PICK_ACTIVITY = "$MODULE_PACKAGE.ui.QuickPickActivity"

  @Volatile private var cachedConfig: FetchConfig? = null

  internal fun isMdmPackage(packageName: String): Boolean =
      packageName == MDM_PACKAGE || packageName == "$MDM_PACKAGE.debug"

  internal fun resolveMdmMimeType(rawMime: String): String = rawMime.trim().ifBlank { "*/*" }

  fun warmup(context: Context) {
    runCatching {
          val res = context.contentResolver.call(Uri.parse(AUTHORITY), "warmup", null, null)
          if (res != null) {
            cachedConfig = FetchConfig.fromBundle(res)
          }
        }
        .onFailure { XposedApi.log("warmup BridgeProvider call failed", it) }
  }

  /**
   * Fetches the active routing config from BridgeProvider, caching the last good value in memory.
   * Never silently falls back to the built-in Tug engine on IPC failure.
   */
  fun fetchConfig(context: Context): FetchConfig? {
    val res =
        runCatching {
              context.contentResolver.call(Uri.parse(AUTHORITY), "getConfig", null, null)
            }
            .onFailure { XposedApi.log("fetchConfig BridgeProvider call failed", it) }
            .getOrNull()
    if (res != null) {
      val loaded = FetchConfig.fromBundle(res)
      cachedConfig = loaded
      return loaded
    }
    val fallback = cachedConfig
    if (fallback != null) {
      XposedApi.log("fetchConfig unavailable; reusing cached target=${fallback.target}")
    }
    return fallback
  }

  /**
   * Routes an intercepted download either to the built-in multi-thread engine, the quick picker, or
   * a configured external downloader app. Returns true if routing succeeded.
   */
  fun routeFromHook(
      launchContext: Context,
      ipcContext: Context,
      config: FetchConfig,
      request: DownloadRequest,
  ): Boolean {
    return when (config.target) {
      FetchConfig.TARGET_BUILTIN -> {
        val bundle =
            request.toBundle().apply { putInt("threads", config.threads) }
        val ok =
            runCatching {
                  ipcContext.contentResolver
                      .call(Uri.parse(AUTHORITY), "enqueueDownload", null, bundle)
                      ?.getBoolean("ok", false) == true
                }
                .onFailure { XposedApi.log("enqueueDownload BridgeProvider call failed", it) }
                .getOrDefault(false)
        if (!ok) {
          // Fallback: launch QuickPickActivity with auto-enqueue so foreground activity context
          // starts the service even on strict background-FGS OEM ROMs.
          val launched =
              launchQuickPick(launchContext, request, autoBuiltin = true, threads = config.threads)
          if (launched) {
            showToast(ipcContext, "ChromeFetch: Added ${shortName(request)} (${config.threads}t)")
          }
          launched
        } else {
          showToast(ipcContext, "ChromeFetch: Added ${shortName(request)} (${config.threads}t)")
          true
        }
      }
      FetchConfig.TARGET_ASK -> {
        launchQuickPick(launchContext, request, autoBuiltin = false, threads = config.threads)
      }
      FetchConfig.TARGET_CHOOSER -> {
        launchExternalChooser(launchContext, request)
      }
      else -> {
        val pkg = FetchConfig.packageFromTarget(config.target)
        if (pkg != null) {
          val ok = launchExternalPackage(launchContext, pkg, request)
          if (ok) {
            showToast(ipcContext, "ChromeFetch: Sent to ${resolveLabel(ipcContext, pkg)}")
          }
          ok
        } else {
          launchExternalChooser(launchContext, request)
        }
      }
    }
  }

  private fun shortName(request: DownloadRequest): String {
    val raw =
        request.fileName.ifBlank {
          request.url.substringAfterLast('/').substringBefore('?').ifBlank { "download" }
        }
    return if (raw.length > 32) raw.take(29) + "…" else raw
  }

  private fun resolveLabel(context: Context, packageName: String): String =
      runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
          }
          .getOrDefault(packageName)

  private fun showToast(context: Context, message: String) {
    Handler(Looper.getMainLooper()).post {
      runCatching { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
    }
  }

  fun launchQuickPick(
      context: Context,
      request: DownloadRequest,
      autoBuiltin: Boolean = false,
      threads: Int = 8,
  ): Boolean =
      runCatching {
            val intent =
                Intent().apply {
                  component = ComponentName(MODULE_PACKAGE, QUICK_PICK_ACTIVITY)
                  putExtras(request.toBundle())
                  putExtra("auto_builtin", autoBuiltin)
                  putExtra("threads", threads)
                  if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            context.startActivity(intent)
            true
          }
          .onFailure { XposedApi.log("Cannot launch QuickPickActivity", it) }
          .getOrDefault(false)

  fun launchExternalPackage(
      context: Context,
      packageName: String,
      request: DownloadRequest,
  ): Boolean {
    if (isMdmPackage(packageName)) {
      return launchMdm(context, packageName, request)
    }
    try {
      val intent = buildExternalIntent(request).apply { setPackage(packageName) }
      if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      context.startActivity(intent)
      return true
    } catch (firstErr: Throwable) {
      return try {
        // Retry without explicit MIME type (some downloaders only register scheme=http/https)
        val fallback =
            Intent(Intent.ACTION_VIEW, Uri.parse(request.url)).apply {
              setPackage(packageName)
              addDownloaderExtras(this, request)
              if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        context.startActivity(fallback)
        true
      } catch (err: Throwable) {
        XposedApi.log("Failed to open downloader $packageName", firstErr)
        showToast(context, "ChromeFetch: failed to open $packageName")
        false
      }
    }
  }

  /**
   * Routes directly to MDM's `.DownloadLink` activity-alias with a non-null MIME type so MDM
   * hands the URL to its downloader (`nativeLinks`) instead of its built-in WebView browser.
   * Falls back to `ACTION_SEND` (`text/plain`), which MDM also sends straight to `nativeLinks`.
   */
  private fun launchMdm(
      context: Context,
      packageName: String,
      request: DownloadRequest,
  ): Boolean {
    try {
      val intent =
          Intent(Intent.ACTION_VIEW).apply {
            component = ComponentName(packageName, "$MDM_PACKAGE$MDM_DOWNLOAD_ALIAS_SUFFIX")
            setDataAndType(Uri.parse(request.url), resolveMdmMimeType(request.mimeType))
            addDownloaderExtras(this, request)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          }
      context.startActivity(intent)
      return true
    } catch (firstErr: Throwable) {
      return try {
        val sendFallback =
            Intent(Intent.ACTION_SEND).apply {
              setPackage(packageName)
              type = "text/plain"
              putExtra(Intent.EXTRA_TEXT, request.url)
              addDownloaderExtras(this, request)
              if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        context.startActivity(sendFallback)
        true
      } catch (err: Throwable) {
        XposedApi.log("Failed to open MDM ($packageName)", firstErr)
        showToast(context, "ChromeFetch: failed to open $packageName")
        false
      }
    }
  }

  fun launchExternalChooser(context: Context, request: DownloadRequest): Boolean =
      runCatching {
            val base = buildExternalIntent(request)
            val chooser =
                Intent.createChooser(base, "Download with").apply {
                  if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            context.startActivity(chooser)
            true
          }
          .onFailure { XposedApi.log("Failed to open download chooser", it) }
          .getOrDefault(false)

  fun buildExternalIntent(request: DownloadRequest): Intent {
    val intent = Intent(Intent.ACTION_VIEW)
    val uri = Uri.parse(request.url)
    val mime = request.mimeType.takeIf { it.isNotBlank() && it != "*/*" }
    if (mime != null) {
      intent.setDataAndType(uri, mime)
    } else {
      intent.data = uri
    }
    addDownloaderExtras(intent, request)
    return intent
  }

  /** Populates header/filename extras understood by ADM, 1DM/IDM+, and generic downloaders. */
  private fun addDownloaderExtras(intent: Intent, request: DownloadRequest) {
    if (request.fileName.isNotBlank()) {
      intent.putExtra("extra_filename", request.fileName)
      intent.putExtra("android.intent.extra.TITLE", request.fileName)
      intent.putExtra("title", request.fileName)
    }
    val headers = Bundle()
    if (request.userAgent.isNotBlank()) {
      headers.putString("User-Agent", request.userAgent)
      intent.putExtra("extra_user_agent", request.userAgent)
    }
    if (request.cookie.isNotBlank()) {
      headers.putString("Cookie", request.cookie)
      intent.putExtra("extra_cookies", request.cookie)
    }
    if (request.referrer.isNotBlank()) {
      headers.putString("Referer", request.referrer)
      intent.putExtra("extra_referer", request.referrer)
      intent.putExtra(Intent.EXTRA_REFERRER, Uri.parse(request.referrer))
    }
    if (!headers.isEmpty) {
      intent.putExtra("android.webkit.extra.HEADERS", headers)
      intent.putExtra("com.android.browser.headers", headers)
    }
  }
}
