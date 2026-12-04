package com.zakir.chromefetch.download

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.zakir.chromefetch.config.DownloadRequest
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

data class ChromeRequestHeaders(
    val url: String,
    val originHost: String,
    val userAgent: String,
    val cookie: String,
    val referrer: String,
    val mimeType: String,
)

/**
 * Persists Chrome request metadata (Cookie / User-Agent / Referer / MIME) per download URL so
 * Tug's HTTP transport can replay Chrome's session context across segments and after pause/resume.
 */
class ChromeHeaderStore(context: Context) {

  private val helper = DbHelper(context.applicationContext)
  private val lock = Any()
  private val cache = ConcurrentHashMap<String, ChromeRequestHeaders>()
  private val redirects = ConcurrentHashMap<String, String>()

  fun save(request: DownloadRequest) {
    val host = hostOf(request.url)
    val entry =
        ChromeRequestHeaders(
            url = request.url,
            originHost = host,
            userAgent = request.userAgent,
            cookie = request.cookie,
            referrer = request.referrer,
            mimeType = request.mimeType,
        )
    cache[request.url] = entry
    synchronized(lock) {
      val values =
          ContentValues().apply {
            put("url", request.url)
            put("origin_host", host)
            put("user_agent", request.userAgent)
            put("cookie", request.cookie)
            put("referrer", request.referrer)
            put("mime_type", request.mimeType)
            put("updated_at", System.currentTimeMillis())
          }
      helper.writableDatabase.insertWithOnConflict(
          TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }
  }

  fun recordRedirect(fromUrl: String, toUrl: String) {
    if (fromUrl == toUrl) return
    val rootUrl = redirects[fromUrl] ?: fromUrl
    redirects[toUrl] = rootUrl
  }

  fun findForUrl(url: String): ChromeRequestHeaders? {
    val lookupKey = redirects[url] ?: url
    cache[lookupKey]?.let { return it }
    synchronized(lock) {
      helper.readableDatabase
          .rawQuery(
              "SELECT url, origin_host, user_agent, cookie, referrer, mime_type FROM $TABLE WHERE url = ?",
              arrayOf(lookupKey),
          )
          .use { c ->
            if (!c.moveToFirst()) return null
            val entry =
                ChromeRequestHeaders(
                    url = c.getString(0),
                    originHost = c.getString(1).orEmpty(),
                    userAgent = c.getString(2).orEmpty(),
                    cookie = c.getString(3).orEmpty(),
                    referrer = c.getString(4).orEmpty(),
                    mimeType = c.getString(5).orEmpty(),
                )
            cache[lookupKey] = entry
            return entry
          }
    }
  }

  fun mimeFor(url: String): String = findForUrl(url)?.mimeType.orEmpty()

  fun remove(url: String) {
    cache.remove(url)
    redirects.entries.removeIf { it.key == url || it.value == url }
    synchronized(lock) {
      helper.writableDatabase.delete(TABLE, "url = ?", arrayOf(url))
    }
  }

  companion object {
    private const val DB_NAME = "chromefetch_headers.db"
    private const val TABLE = "request_headers"

    fun hostOf(url: String): String =
        runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("")

    /** Sends stored Cookie only on matching host or subdomain of the original Chrome request URL. */
    fun shouldAttachCookie(originHost: String, targetHost: String): Boolean {
      if (originHost.isBlank() || targetHost.isBlank()) return false
      return targetHost == originHost || targetHost.endsWith(".$originHost")
    }
  }

  private class DbHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
      db.execSQL(
          """
          CREATE TABLE IF NOT EXISTS $TABLE (
              url TEXT PRIMARY KEY,
              origin_host TEXT NOT NULL,
              user_agent TEXT NOT NULL,
              cookie TEXT NOT NULL,
              referrer TEXT NOT NULL,
              mime_type TEXT NOT NULL,
              updated_at INTEGER NOT NULL
          )
          """
              .trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
  }
}
