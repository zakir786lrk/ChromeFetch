package com.zakir.chromefetch.download

import cc.nanio.tug.core.engine.http.HttpCall
import cc.nanio.tug.core.engine.http.HttpRequest
import cc.nanio.tug.core.engine.http.HttpResponse
import cc.nanio.tug.core.engine.http.HttpTransport
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Custom OkHttp implementation of Tug's [HttpTransport] that attaches Chrome's User-Agent,
 * Referer, and host-scoped Cookie headers across probes, redirects, and multi-connection ranges.
 */
class ChromeHeaderTransport(
    private val headerStore: ChromeHeaderStore,
    private val client: OkHttpClient = defaultClient(),
) : HttpTransport {

  override fun newCall(request: HttpRequest): HttpCall =
      ChromeOkHttpCall(client, headerStore, request)

  override fun close() {
    runCatching { client.connectionPool.evictAll() }
    runCatching { client.dispatcher.executorService.shutdown() }
  }

  companion object {
    private const val MAX_REDIRECTS = 10
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    fun defaultClient(): OkHttpClient =
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(32, 5, TimeUnit.MINUTES))
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
  }

  private class ChromeOkHttpCall(
      private val client: OkHttpClient,
      private val headerStore: ChromeHeaderStore,
      private val request: HttpRequest,
  ) : HttpCall {

    @Volatile private var cancelled = false
    @Volatile private var currentCall: Call? = null
    @Volatile private var lastResponse: Response? = null

    override fun execute(): HttpResponse {
      var currentUrl = request.url.toHttpUrlOrNull()
          ?: throw IOException("Invalid download URL: ${request.url}")
      var method = request.method.ifBlank { "GET" }
      var redirects = 0
      val chromeHeaders = headerStore.findForUrl(request.url)

      while (true) {
        if (cancelled) throw IOException("Cancelled")
        val targetUrlStr = currentUrl.toString()
        val builder = Request.Builder().url(currentUrl).method(method, null)

        val ua = chromeHeaders?.userAgent?.takeIf { it.isNotBlank() } ?: "ChromeFetch/1.0"
        builder.header("User-Agent", ua)

        val ref = chromeHeaders?.referrer?.takeIf { it.isNotBlank() }
        if (ref != null) builder.header("Referer", ref)

        val cookie = chromeHeaders?.cookie?.takeIf { it.isNotBlank() }
        if (cookie != null &&
            ChromeHeaderStore.shouldAttachCookie(chromeHeaders.originHost, currentUrl.host.lowercase())) {
          builder.header("Cookie", cookie)
        }

        request.headers.forEach { (name, value) -> builder.header(name, value) }

        val call = client.newCall(builder.build())
        currentCall = call
        val response = call.execute()

        if (response.code in REDIRECT_CODES && redirects < MAX_REDIRECTS) {
          val location = response.header("Location")
          val nextUrl = if (!location.isNullOrBlank()) currentUrl.resolve(location) else null
          response.close()
          if (nextUrl != null) {
            headerStore.recordRedirect(targetUrlStr, nextUrl.toString())
            if (response.code == 303 && method != "HEAD") {
              method = "GET"
            }
            currentUrl = nextUrl
            redirects++
            continue
          }
        }

        lastResponse = response
        return ChromeOkHttpResponse(response, targetUrlStr)
      }
    }

    override fun cancel() {
      cancelled = true
      runCatching { currentCall?.cancel() }
      runCatching { lastResponse?.close() }
    }

    override fun close() = cancel()
  }

  private class ChromeOkHttpResponse(
      private val response: Response,
      override val finalUrl: String,
  ) : HttpResponse {

    override val code: Int
      get() = response.code

    override val contentLength: Long?
      get() = response.body.contentLength().takeIf { it >= 0L }

    override fun header(name: String): String? = response.header(name)

    override fun body(): InputStream = response.body.byteStream()

    override fun close() {
      runCatching { response.close() }
    }
  }
}
