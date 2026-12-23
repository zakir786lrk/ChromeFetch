package com.zakir.chromefetch.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.zakir.chromefetch.config.DownloadRequest
import com.zakir.chromefetch.config.FetchConfig
import com.zakir.chromefetch.download.TugRuntime
import org.json.JSONObject

data class ScopedAppRecord(val packageName: String, val label: String)

object ScopedAppsStore {
  private const val PREFS = "chromefetch_scoped_apps"
  private const val KEY = "apps_json"

  fun record(context: Context, packageName: String, label: String) {
    if (packageName.isBlank()) return
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val obj = runCatching { JSONObject(prefs.getString(KEY, "{}") ?: "{}") }.getOrDefault(JSONObject())
    obj.put(packageName, label.ifBlank { packageName })
    prefs.edit().putString(KEY, obj.toString()).apply()
  }

  fun list(context: Context): List<ScopedAppRecord> {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val obj = runCatching { JSONObject(prefs.getString(KEY, "{}") ?: "{}") }.getOrDefault(JSONObject())
    return obj.keys()
        .asSequence()
        .map { pkg -> ScopedAppRecord(pkg, obj.optString(pkg, pkg)) }
        .sortedBy { it.label.lowercase() }
        .toList()
  }
}

class BridgeProvider : ContentProvider() {

  override fun onCreate(): Boolean = true

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
    val ctx = context ?: return null
    return when (method) {
      "ping" -> Bundle().apply { putBoolean("ok", true) }
      "warmup" -> {
        val config = FetchConfig.load(ctx)
        if (config.target == FetchConfig.TARGET_BUILTIN || config.target == FetchConfig.TARGET_ASK) {
          TugRuntime.ensureInitialized(ctx)
        }
        config.toBundle().apply { putBoolean("ok", true) }
      }
      "reportScopedApp" -> {
        val pkg = extras?.getString("package").orEmpty()
        val label = extras?.getString("label").orEmpty()
        ScopedAppsStore.record(ctx, pkg, label)
        Bundle().apply { putBoolean("ok", true) }
      }
      "getConfig" -> FetchConfig.load(ctx).toBundle()
      "enqueueDownload" -> {
        val request = DownloadRequest.fromBundle(extras)
        val threads = extras?.getInt("threads", FetchConfig.load(ctx).threads) ?: 8
        val ok =
            if (request != null) {
              runCatching {
                    TugRuntime.enqueue(ctx, request, threads)
                    true
                  }
                  .getOrDefault(false)
            } else {
              false
            }
        Bundle().apply { putBoolean("ok", ok) }
      }
      else -> null
    }
  }

  override fun query(
      uri: Uri,
      projection: Array<out String>?,
      selection: String?,
      selectionArgs: Array<out String>?,
      sortOrder: String?,
  ): Cursor? = null

  override fun getType(uri: Uri): String? = null

  override fun insert(uri: Uri, values: ContentValues?): Uri? = null

  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

  override fun update(
      uri: Uri,
      values: ContentValues?,
      selection: String?,
      selectionArgs: Array<out String>?,
  ): Int = 0
}
