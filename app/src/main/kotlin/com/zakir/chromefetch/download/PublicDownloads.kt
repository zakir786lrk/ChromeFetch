package com.zakir.chromefetch.download

import android.app.DownloadManager
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import cc.nanio.tug.core.model.TaskView
import cc.nanio.tug.core.store.TaskFileDeleter
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface PublishResult {
  data class Success(val location: String, val fileName: String) : PublishResult

  data class Failure(val message: String) : PublishResult
}

/**
 * Publishes completed downloads from ChromeFetch's private staging area into the system's public
 * `Download/` directory without ever overwriting existing files.
 */
object PublicDownloads {
  private const val COPY_BUFFER = 64 * 1024

  fun publish(context: Context, source: File, preferredName: String, mimeHint: String): PublishResult {
    if (!source.exists()) return PublishResult.Failure("Source file missing: ${source.name}")
    val mime = resolveMime(preferredName, mimeHint)
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      publishViaMediaStore(context, source, preferredName, mime)
    } else {
      publishLegacy(source, preferredName)
    }
  }

  private fun publishViaMediaStore(
      context: Context,
      source: File,
      preferredName: String,
      mime: String,
  ): PublishResult {
    val resolver = context.contentResolver
    val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val relPath = "${Environment.DIRECTORY_DOWNLOADS}/"
    val finalName = uniqueMediaStoreName(resolver, collection, relPath, preferredName)
    var inserted: Uri? = null
    return try {
      val values =
          ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, finalName)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, relPath)
            put(MediaStore.Downloads.IS_PENDING, 1)
          }
      val uri =
          resolver.insert(collection, values)
              ?: return PublishResult.Failure("MediaStore insert failed")
      inserted = uri
      resolver.openOutputStream(uri)?.use { out ->
        source.inputStream().use { input -> input.copyTo(out, COPY_BUFFER) }
      } ?: throw IOException("Cannot open output stream for $finalName")
      resolver.update(
          uri,
          ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
          null,
          null,
      )
      source.delete()
      PublishResult.Success(uri.toString(), finalName)
    } catch (t: Throwable) {
      inserted?.let { runCatching { resolver.delete(it, null, null) } }
      PublishResult.Failure(t.message ?: t.javaClass.simpleName)
    }
  }

  @Suppress("DEPRECATION")
  private fun publishLegacy(source: File, preferredName: String): PublishResult {
    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    if (!dir.exists() && !dir.mkdirs()) {
      return PublishResult.Failure("Cannot create Download folder")
    }
    val (base, ext) = splitName(preferredName)
    var target = File(dir, preferredName)
    var index = 1
    while (target.exists() && index <= 999) {
      val candidate = if (ext.isNotEmpty()) "$base ($index).$ext" else "$base ($index)"
      target = File(dir, candidate)
      index++
    }
    return try {
      source.copyTo(target, overwrite = false)
      source.delete()
      PublishResult.Success(target.absolutePath, target.name)
    } catch (t: Throwable) {
      runCatching { target.delete() }
      PublishResult.Failure(t.message ?: t.javaClass.simpleName)
    }
  }

  private fun uniqueMediaStoreName(
      resolver: ContentResolver,
      collection: Uri,
      relativePath: String,
      preferredName: String,
  ): String {
    val (base, ext) = splitName(preferredName)
    var candidate = preferredName
    var index = 1
    while (mediaStoreExists(resolver, collection, relativePath, candidate) && index <= 999) {
      candidate = if (ext.isNotEmpty()) "$base ($index).$ext" else "$base ($index)"
      index++
    }
    return candidate
  }

  private fun mediaStoreExists(
      resolver: ContentResolver,
      collection: Uri,
      relativePath: String,
      name: String,
  ): Boolean {
    val cursor =
        resolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(relativePath, name),
            null,
        ) ?: return false
    return cursor.use { it.count > 0 }
  }

  fun splitName(name: String): Pair<String, String> {
    val dot = name.lastIndexOf('.')
    return if (dot > 0 && dot < name.length - 1) {
      name.substring(0, dot) to name.substring(dot + 1)
    } else {
      name to ""
    }
  }

  private val fallbackMime =
      mapOf(
          "apk" to "application/vnd.android.package-archive",
          "pdf" to "application/pdf",
          "zip" to "application/zip",
          "7z" to "application/x-7z-compressed",
          "rar" to "application/vnd.rar",
          "tar" to "application/x-tar",
          "gz" to "application/gzip",
          "mp4" to "video/mp4",
          "mkv" to "video/x-matroska",
          "webm" to "video/webm",
          "mp3" to "audio/mpeg",
          "m4a" to "audio/mp4",
          "flac" to "audio/flac",
          "jpg" to "image/jpeg",
          "jpeg" to "image/jpeg",
          "png" to "image/png",
          "webp" to "image/webp",
          "txt" to "text/plain",
      )

  fun mimeOf(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val platformMime = runCatching { MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext) }.getOrNull()
    return platformMime ?: fallbackMime[ext] ?: "application/octet-stream"
  }

  fun resolveMime(fileName: String, mimeHint: String): String {
    val byExt = mimeOf(fileName)
    if (byExt != "application/octet-stream") return byExt
    val cleaned = mimeHint.trim()
    if (cleaned.isNotBlank() &&
        cleaned != "*/*" &&
        !cleaned.equals("application/octet-stream", ignoreCase = true) &&
        !cleaned.equals("binary/octet-stream", ignoreCase = true)) {
      return cleaned
    }
    return "application/octet-stream"
  }

  @Suppress("DEPRECATION")
  private fun resolveReadableDownloadFile(
      context: Context,
      mediaUri: Uri,
      displayName: String,
  ): File? {
    runCatching {
          context.contentResolver
              .query(mediaUri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
              ?.use { c ->
                if (c.moveToFirst()) {
                  val path = c.getString(0)
                  if (!path.isNullOrBlank()) {
                    val f = File(path)
                    if (f.exists() && f.canRead()) return f
                  }
                }
              }
        }
    val candidate =
        File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            displayName,
        )
    return candidate.takeIf { it.exists() && it.canRead() }
  }

  fun openTaskFile(context: Context, task: TaskView, mimeHint: String) {
    val displayName = task.fileName ?: task.name
    val rawPath = task.path
    val targetUri: Uri =
        if (rawPath.startsWith("content://")) {
          val mediaUri = Uri.parse(rawPath)
          val directFile = resolveReadableDownloadFile(context, mediaUri, displayName)
          if (directFile != null) {
            runCatching {
                  FileProvider.getUriForFile(
                      context, "${context.packageName}.fileprovider", directFile)
                }
                .getOrDefault(mediaUri)
          } else {
            mediaUri
          }
        } else {
          val file = File(rawPath)
          if (!file.exists()) {
            Toast.makeText(context, "File not found: $displayName", Toast.LENGTH_SHORT).show()
            return
          }
          runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
              }
              .getOrNull()
              ?: run {
                Toast.makeText(context, "Cannot share file path", Toast.LENGTH_SHORT).show()
                return
              }
        }

    var mime = resolveMime(displayName, mimeHint)
    if (mime == "application/octet-stream") {
      mime =
          context.contentResolver.getType(targetUri)?.takeIf { it.isNotBlank() } ?: "*/*"
    }

    val directIntent =
        Intent(Intent.ACTION_VIEW).apply {
          setDataAndType(targetUri, mime)
          addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    if (runCatching { context.startActivity(directIntent) }.isSuccess) return

    val chooserIntent =
        Intent.createChooser(
                Intent(Intent.ACTION_VIEW).apply {
                  setDataAndType(targetUri, "*/*")
                  addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
                "Open $displayName",
            )
            .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
    if (runCatching { context.startActivity(chooserIntent) }.isSuccess) return

    val downloadsIntent =
        Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    runCatching { context.startActivity(downloadsIntent) }
        .onFailure {
          Toast.makeText(context, "No app can open $displayName", Toast.LENGTH_SHORT).show()
        }
  }
}

class ChromeFetchFileDeleter(
    private val context: Context,
    private val headerStore: ChromeHeaderStore,
) : TaskFileDeleter {

  override suspend fun delete(task: TaskView) =
      withContext(Dispatchers.IO) {
        headerStore.remove(task.url)
        val path = task.path
        if (path.startsWith("content://")) {
          runCatching { context.contentResolver.delete(Uri.parse(path), null, null) }
        } else {
          runCatching { File(path).delete() }
        }
        if (!task.saveDir.startsWith("content://")) {
          val base = File(task.saveDir, task.fileName ?: task.name)
          SIDECAR_SUFFIXES.forEach { suffix -> runCatching { File(base.path + suffix).delete() } }
        }
      }

  private companion object {
    val SIDECAR_SUFFIXES = listOf(".part", ".tug.json", ".tug.json.tmp")
  }
}

object OrphanFiles {
  private val SIDECAR_SUFFIXES = listOf(".part", ".tug.json", ".tug.json.tmp")

  fun clean(stagingDir: File, tasks: List<TaskView>): Int {
    if (!stagingDir.isDirectory) return 0
    val keep =
        tasks
            .mapNotNull { it.fileName?.takeIf { n -> n.isNotBlank() } ?: it.name.takeIf { n -> n.isNotBlank() } }
            .toSet()
    var removed = 0
    stagingDir.listFiles()?.forEach { file ->
      val suffix = SIDECAR_SUFFIXES.firstOrNull { file.name.endsWith(it) } ?: return@forEach
      val baseName = file.name.removeSuffix(suffix)
      if (baseName !in keep && runCatching { file.delete() }.getOrDefault(false)) {
        removed++
      }
    }
    return removed
  }
}
