package com.zakir.chromefetch.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.zakir.chromefetch.config.DownloadRequest
import com.zakir.chromefetch.config.FetchConfig
import com.zakir.chromefetch.download.TugRuntime

class BridgeProvider : ContentProvider() {

  override fun onCreate(): Boolean = true

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
    val ctx = context ?: return null
    return when (method) {
      "ping" -> Bundle().apply { putBoolean("ok", true) }
      "warmup" -> {
        TugRuntime.ensureInitialized(ctx)
        Bundle().apply { putBoolean("ok", true) }
      }
      "getConfig" -> {
        TugRuntime.ensureInitialized(ctx)
        FetchConfig.load(ctx).toBundle()
      }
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
