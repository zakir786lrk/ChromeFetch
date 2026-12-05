package com.zakir.chromefetch.config

import android.content.Context
import android.os.Bundle

data class FetchConfig(
    val enabled: Boolean = true,
    val target: String = TARGET_BUILTIN,
    val threads: Int = 8,
    val minSizeMb: Int = 0,
    val cancelChromeDownload: Boolean = true,
    val maxConcurrent: Int = 3,
    val wifiOnly: Boolean = false,
    val speedLimitKib: Long = 0L,
    val interceptDownloadManager: Boolean = true,
    val disabledDmPackages: Set<String> = emptySet(),
) {
  fun toBundle(): Bundle =
      Bundle().apply {
        putBoolean(KEY_ENABLED, enabled)
        putString(KEY_TARGET, target)
        putInt(KEY_THREADS, threads)
        putInt(KEY_MIN_SIZE_MB, minSizeMb)
        putBoolean(KEY_CANCEL_CHROME, cancelChromeDownload)
        putInt(KEY_MAX_CONCURRENT, maxConcurrent)
        putBoolean(KEY_WIFI_ONLY, wifiOnly)
        putLong(KEY_SPEED_LIMIT_KIB, speedLimitKib)
        putBoolean(KEY_INTERCEPT_DM, interceptDownloadManager)
        putString(KEY_DISABLED_DM_PKGS, disabledDmPackages.joinToString(","))
      }

  companion object {
    const val PREFS_NAME = "chromefetch_prefs"
    const val TARGET_BUILTIN = "builtin"
    const val TARGET_ASK = "ask"
    const val TARGET_CHOOSER = "chooser"
    const val TARGET_PKG_PREFIX = "pkg:"

    private const val KEY_ENABLED = "enabled"
    private const val KEY_TARGET = "target"
    private const val KEY_THREADS = "threads"
    private const val KEY_MIN_SIZE_MB = "min_size_mb"
    private const val KEY_CANCEL_CHROME = "cancel_chrome"
    private const val KEY_MAX_CONCURRENT = "max_concurrent"
    private const val KEY_WIFI_ONLY = "wifi_only"
    private const val KEY_SPEED_LIMIT_KIB = "speed_limit_kib"
    private const val KEY_INTERCEPT_DM = "intercept_dm"
    private const val KEY_DISABLED_DM_PKGS = "disabled_dm_pkgs"

    fun packageFromTarget(target: String): String? =
        if (target.startsWith(TARGET_PKG_PREFIX)) target.removePrefix(TARGET_PKG_PREFIX) else null

    fun targetForPackage(packageName: String): String = "$TARGET_PKG_PREFIX$packageName"

    fun parsePackageSet(raw: String?): Set<String> =
        raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()

    fun load(context: Context): FetchConfig {
      val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      return FetchConfig(
          enabled = prefs.getBoolean(KEY_ENABLED, true),
          target = prefs.getString(KEY_TARGET, TARGET_BUILTIN) ?: TARGET_BUILTIN,
          threads = prefs.getInt(KEY_THREADS, 8).coerceIn(1, 32),
          minSizeMb = prefs.getInt(KEY_MIN_SIZE_MB, 0).coerceAtLeast(0),
          cancelChromeDownload = prefs.getBoolean(KEY_CANCEL_CHROME, true),
          maxConcurrent = prefs.getInt(KEY_MAX_CONCURRENT, 3).coerceIn(1, 6),
          wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, false),
          speedLimitKib = prefs.getLong(KEY_SPEED_LIMIT_KIB, 0L).coerceAtLeast(0L),
          interceptDownloadManager = prefs.getBoolean(KEY_INTERCEPT_DM, true),
          disabledDmPackages = parsePackageSet(prefs.getString(KEY_DISABLED_DM_PKGS, "")),
      )
    }

    fun save(context: Context, config: FetchConfig) {
      context
          .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
          .edit()
          .putBoolean(KEY_ENABLED, config.enabled)
          .putString(KEY_TARGET, config.target)
          .putInt(KEY_THREADS, config.threads.coerceIn(1, 32))
          .putInt(KEY_MIN_SIZE_MB, config.minSizeMb.coerceAtLeast(0))
          .putBoolean(KEY_CANCEL_CHROME, config.cancelChromeDownload)
          .putInt(KEY_MAX_CONCURRENT, config.maxConcurrent.coerceIn(1, 6))
          .putBoolean(KEY_WIFI_ONLY, config.wifiOnly)
          .putLong(KEY_SPEED_LIMIT_KIB, config.speedLimitKib.coerceAtLeast(0L))
          .putBoolean(KEY_INTERCEPT_DM, config.interceptDownloadManager)
          .putString(KEY_DISABLED_DM_PKGS, config.disabledDmPackages.joinToString(","))
          .apply()
    }

    fun fromBundle(bundle: Bundle?): FetchConfig {
      if (bundle == null) return FetchConfig()
      return FetchConfig(
          enabled = bundle.getBoolean(KEY_ENABLED, true),
          target = bundle.getString(KEY_TARGET, TARGET_BUILTIN) ?: TARGET_BUILTIN,
          threads = bundle.getInt(KEY_THREADS, 8).coerceIn(1, 32),
          minSizeMb = bundle.getInt(KEY_MIN_SIZE_MB, 0).coerceAtLeast(0),
          cancelChromeDownload = bundle.getBoolean(KEY_CANCEL_CHROME, true),
          maxConcurrent = bundle.getInt(KEY_MAX_CONCURRENT, 3).coerceIn(1, 6),
          wifiOnly = bundle.getBoolean(KEY_WIFI_ONLY, false),
          speedLimitKib = bundle.getLong(KEY_SPEED_LIMIT_KIB, 0L).coerceAtLeast(0L),
          interceptDownloadManager = bundle.getBoolean(KEY_INTERCEPT_DM, true),
          disabledDmPackages = parsePackageSet(bundle.getString(KEY_DISABLED_DM_PKGS, "")),
      )
    }
  }
}

data class DownloadRequest(
    val url: String,
    val fileName: String,
    val mimeType: String,
    val referrer: String,
    val userAgent: String,
    val cookie: String,
    val totalBytes: Long,
    val sourcePackage: String,
) {
  fun toBundle(): Bundle =
      Bundle().apply {
        putString("url", url)
        putString("fileName", fileName)
        putString("mimeType", mimeType)
        putString("referrer", referrer)
        putString("userAgent", userAgent)
        putString("cookie", cookie)
        putLong("totalBytes", totalBytes)
        putString("sourcePackage", sourcePackage)
      }

  companion object {
    fun fromBundle(bundle: Bundle?): DownloadRequest? {
      val url = bundle?.getString("url")?.takeIf { it.isNotBlank() } ?: return null
      return DownloadRequest(
          url = url,
          fileName = bundle.getString("fileName").orEmpty(),
          mimeType = bundle.getString("mimeType").orEmpty(),
          referrer = bundle.getString("referrer").orEmpty(),
          userAgent = bundle.getString("userAgent").orEmpty(),
          cookie = bundle.getString("cookie").orEmpty(),
          totalBytes = bundle.getLong("totalBytes", -1L),
          sourcePackage = bundle.getString("sourcePackage").orEmpty(),
      )
    }
  }
}
