package com.zakir.chromefetch.hook

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebSettings
import com.zakir.chromefetch.config.DownloadRequest
import com.zakir.chromefetch.config.DownloaderRouter
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

private data class CapturedItem(
    val nameSpace: String,
    val id: String,
    val title: String,
    val filter: Int,
    val isTransient: Boolean,
    val isSuggested: Boolean,
    val totalSizeBytes: Long,
    val mimeType: String,
    val url: String,
    val originalUrl: String,
    val isOffTheRecord: Boolean,
    val referrerUrl: String,
    val state: Int,
)

object DownloadHook {

  @Volatile var isInit = false
  @Volatile private var appContext: WeakReference<Context>? = null
  @Volatile private var packageName: String = ""

  private val capturedItems = Collections.synchronizedMap(WeakHashMap<Any, CapturedItem>())
  private val seenKeys = Collections.synchronizedSet(LinkedHashSet<String>())

  fun updateContext(ctx: Context, pkg: String) {
    appContext = WeakReference(ctx)
    if (packageName.isEmpty()) packageName = pkg
  }

  fun init(classLoader: ClassLoader, ctx: Context, pkg: String) {
    updateContext(ctx, pkg)
    if (isInit) return
    isInit = true

    hookOfflineItemBridge(classLoader)
    hookOfflineContentAggregatorBridge(classLoader)
    hookLegacyDownloadController(classLoader)
  }

  private fun parseGurl(gurl: Any?): String {
    if (gurl == null) return ""
    if (gurl is String) return gurl
    val getSpec =
        findMethodOrNull(gurl::class.java) {
          name == "getSpec" && parameterTypes.isEmpty() && returnType == String::class.java
        }
    if (getSpec != null) {
      return runCatching { getSpec.invoke(gurl) as? String }.getOrNull().orEmpty()
    }
    val specField =
        gurl::class
            .java
            .declaredFields
            .filter { !Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .run { find { it.name == "mSpec" } ?: firstDeclared() }
            ?.also { it.isAccessible = true }
    return runCatching { specField?.get(gurl) as? String }.getOrNull().orEmpty()
  }

  private fun hookOfflineItemBridge(classLoader: ClassLoader) {
    val bridgeClass =
        runCatching {
              classLoader.loadClass(
                  "org.chromium.components.offline_items_collection.bridges.OfflineItemBridge")
            }
            .getOrNull()
            ?: return

    val factory =
        findMethodOrNull(bridgeClass) {
          name == "createOfflineItemAndMaybeAddToList" && Modifier.isStatic(modifiers)
        }
            ?: return

    val gurlClass = runCatching { classLoader.loadClass("org.chromium.url.GURL") }.getOrNull()
    val paramTypes = factory.parameterTypes

    // Locate parameter offsets dynamically so trailing field additions across Chrome releases do not
    // shift indexes.
    val gurlIndexes = paramTypes.indices.filter { gurlClass != null && paramTypes[it] == gurlClass }
    val urlIdx = gurlIndexes.getOrNull(0) ?: -1
    val origUrlIdx = gurlIndexes.getOrNull(1) ?: -1
    val referrerIdx = gurlIndexes.getOrNull(2) ?: -1
    val mimeIdx = if (urlIdx > 0 && paramTypes[urlIdx - 1] == String::class.java) urlIdx - 1 else -1

    val boolIndexes = paramTypes.indices.filter { paramTypes[it] == Boolean::class.java }
    val transientIdx = boolIndexes.getOrNull(0) ?: -1
    val suggestedIdx = boolIndexes.getOrNull(1) ?: -1
    val otrIdx =
        if (origUrlIdx >= 0 && origUrlIdx + 1 < paramTypes.size &&
            paramTypes[origUrlIdx + 1] == Boolean::class.java) {
          origUrlIdx + 1
        } else {
          -1
        }
    val stateIdx =
        if (referrerIdx >= 0 &&
            referrerIdx + 2 < paramTypes.size &&
            paramTypes[referrerIdx + 2] == Int::class.java) {
          referrerIdx + 2
        } else {
          -1
        }
    val filterIdx = paramTypes.indexOfFirst { it == Int::class.java }
    val sizeIdx = paramTypes.indexOfFirst { it == Long::class.java }

    factory.hookAfter { param ->
      val item = param.result ?: return@hookAfter
      val args = param.args
      val nameSpace = args.getOrNull(1) as? String ?: ""
      val id = args.getOrNull(2) as? String ?: ""
      val title = args.getOrNull(3) as? String ?: ""
      val filter = if (filterIdx >= 0) (args.getOrNull(filterIdx) as? Int ?: 5) else 5
      val isTransient =
          if (transientIdx >= 0) (args.getOrNull(transientIdx) as? Boolean ?: false) else false
      val isSuggested =
          if (suggestedIdx >= 0) (args.getOrNull(suggestedIdx) as? Boolean ?: false) else false
      val totalSize = if (sizeIdx >= 0) (args.getOrNull(sizeIdx) as? Long ?: -1L) else -1L
      val mimeType = if (mimeIdx >= 0) (args.getOrNull(mimeIdx) as? String ?: "") else ""
      val url = if (urlIdx >= 0) parseGurl(args.getOrNull(urlIdx)) else ""
      val origUrl = if (origUrlIdx >= 0) parseGurl(args.getOrNull(origUrlIdx)) else ""
      val isOtr = if (otrIdx >= 0) (args.getOrNull(otrIdx) as? Boolean ?: false) else false
      val referrer = if (referrerIdx >= 0) parseGurl(args.getOrNull(referrerIdx)) else ""
      val state = if (stateIdx >= 0) (args.getOrNull(stateIdx) as? Int ?: 0) else 0

      capturedItems[item] =
          CapturedItem(
              nameSpace = nameSpace,
              id = id,
              title = title,
              filter = filter,
              isTransient = isTransient,
              isSuggested = isSuggested,
              totalSizeBytes = totalSize,
              mimeType = mimeType,
              url = url,
              originalUrl = origUrl,
              isOffTheRecord = isOtr,
              referrerUrl = referrer,
              state = state,
          )
    }
    XposedApi.log("Hooked OfflineItemBridge")
  }

  private fun hookOfflineContentAggregatorBridge(classLoader: ClassLoader) {
    val bridgeClass =
        runCatching {
              classLoader.loadClass(
                  "org.chromium.components.offline_items_collection.OfflineContentAggregatorBridge")
            }
            .getOrNull()
            ?: return

    val contentIdClass =
        runCatching {
              classLoader.loadClass("org.chromium.components.offline_items_collection.ContentId")
            }
            .getOrNull()
    val contentIdCtor: Constructor<*>? =
        contentIdClass?.declaredConstructors?.firstOrNull {
          it.parameterTypes.size == 2 &&
              it.parameterTypes[0] == String::class.java &&
              it.parameterTypes[1] == String::class.java
        }?.also { it.isAccessible = true }

    // Locate removeItem(ContentId) and cancelDownload(ContentId) — declaration order in
    // OfflineContentAggregatorBridge is removeItem (0), cancelDownload (1), pauseDownload (2)...
    val contentIdMethods: List<Method> =
        if (contentIdClass != null) {
          bridgeClass.declaredMethods
              .filter {
                !Modifier.isStatic(it.modifiers) &&
                    it.returnType == Void.TYPE &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == contentIdClass
              }
              .onEach { it.isAccessible = true }
        } else {
          emptyList()
        }

    val removeMethod =
        contentIdMethods.firstOrNull { it.name == "removeItem" }
            ?: contentIdMethods.filter { r8Rank(it.name) != Int.MAX_VALUE }
                .sortedBy { r8Rank(it.name) }
                .getOrNull(0)
    val cancelMethod =
        contentIdMethods.firstOrNull { it.name == "cancelDownload" }
            ?: contentIdMethods.filter { r8Rank(it.name) != Int.MAX_VALUE }
                .sortedBy { r8Rank(it.name) }
                .getOrNull(1)

    val onItemsAdded =
        findMethodOrNull(bridgeClass) {
          name == "onItemsAdded" && parameterTypes.size == 1
        }
            ?: return

    onItemsAdded.hookBefore { param ->
      @Suppress("UNCHECKED_CAST")
      val items = param.args.getOrNull(0) as? MutableList<Any?> ?: return@hookBefore
      if (items.isEmpty()) return@hookBefore

      val ctx = appContext?.get() ?: return@hookBefore
      val config = DownloaderRouter.fetchConfig(ctx)
      if (!config.enabled) return@hookBefore

      val bridge = param.thisObjectOrNull ?: return@hookBefore
      val iterator = items.iterator()
      while (iterator.hasNext()) {
        val item = iterator.next() ?: continue
        val captured = capturedItems[item] ?: continue
        if (!shouldIntercept(captured, config.minSizeMb)) continue

        val key = "${captured.nameSpace}:${captured.id}"
        if (!markSeen(key)) continue

        val targetUrl = captured.url.ifBlank { captured.originalUrl }
        val request = buildRequest(ctx, targetUrl, captured.title, captured.mimeType, captured.referrerUrl, captured.totalSizeBytes, captured.isOffTheRecord)
        val routed = DownloaderRouter.routeFromHook(ctx, config, request)
        if (routed && config.cancelChromeDownload) {
          iterator.remove()
          if (contentIdCtor != null) {
            val cid = runCatching { contentIdCtor.newInstance(captured.nameSpace, captured.id) }.getOrNull()
            if (cid != null) {
              Handler(Looper.getMainLooper()).post {
                runCatching { cancelMethod?.invoke(bridge, cid) }
                runCatching { removeMethod?.invoke(bridge, cid) }
              }
            }
          }
        }
      }
      if (items.isEmpty()) {
        param.result = null
      }
    }
    XposedApi.log("Hooked OfflineContentAggregatorBridge")
  }

  private fun hookLegacyDownloadController(classLoader: ClassLoader) {
    val controllerClass =
        runCatching {
              classLoader.loadClass("org.chromium.chrome.browser.download.DownloadController")
            }
            .getOrNull()
            ?: return

    val enqueue =
        findMethodOrNull(controllerClass) {
          name == "enqueueAndroidDownloadManagerRequest" && Modifier.isStatic(modifiers)
        }
            ?: return

    enqueue.hookBefore { param ->
      val ctx = appContext?.get() ?: return@hookBefore
      val config = DownloaderRouter.fetchConfig(ctx)
      if (!config.enabled) return@hookBefore

      val args = param.args
      val url = parseGurl(args.getOrNull(0))
      if (!url.startsWith("http://", ignoreCase = true) &&
          !url.startsWith("https://", ignoreCase = true)) {
        return@hookBefore
      }
      val userAgent = args.getOrNull(1) as? String ?: ""
      val fileName = args.getOrNull(2) as? String ?: ""
      val mimeType = args.getOrNull(3) as? String ?: ""
      val cookie = args.getOrNull(4) as? String ?: ""
      val referrer = parseGurl(args.getOrNull(5))

      val request =
          DownloadRequest(
              url = url,
              fileName = fileName,
              mimeType = mimeType,
              referrer = referrer,
              userAgent = userAgent.ifBlank { defaultUserAgent(ctx) },
              cookie = cookie,
              totalBytes = -1L,
              sourcePackage = packageName,
          )
      if (DownloaderRouter.routeFromHook(ctx, config, request) && config.cancelChromeDownload) {
        param.result = null
      }
    }
    XposedApi.log("Hooked DownloadController.enqueueAndroidDownloadManagerRequest")
  }

  private fun shouldIntercept(item: CapturedItem, minSizeMb: Int): Boolean {
    if (item.isTransient || item.isSuggested) return false
    if (item.nameSpace.contains("OFFLINE_PAGE", ignoreCase = true)) return false
    if (item.state != 0 && item.state != 1) return false
    if (item.filter == 0 &&
        (item.mimeType.isBlank() ||
            item.mimeType.equals("text/html", ignoreCase = true) ||
            item.mimeType.equals("multipart/related", ignoreCase = true))) {
      return false
    }
    val url = item.url.ifBlank { item.originalUrl }
    if (!url.startsWith("http://", ignoreCase = true) &&
        !url.startsWith("https://", ignoreCase = true)) {
      return false
    }
    if (minSizeMb > 0 && item.totalSizeBytes > 0) {
      val minBytes = minSizeMb * 1024L * 1024L
      if (item.totalSizeBytes < minBytes) return false
    }
    return true
  }

  private fun markSeen(key: String): Boolean {
    synchronized(seenKeys) {
      if (!seenKeys.add(key)) return false
      if (seenKeys.size > 256) {
        val first = seenKeys.firstOrNull()
        if (first != null) seenKeys.remove(first)
      }
      return true
    }
  }

  private fun buildRequest(
      ctx: Context,
      url: String,
      fileName: String,
      mimeType: String,
      referrer: String,
      totalBytes: Long,
      isOffTheRecord: Boolean,
  ): DownloadRequest {
    val cookie =
        if (isOffTheRecord) ""
        else runCatching { CookieManager.getInstance().getCookie(url).orEmpty() }.getOrDefault("")
    return DownloadRequest(
        url = url,
        fileName = fileName,
        mimeType = mimeType,
        referrer = referrer,
        userAgent = defaultUserAgent(ctx),
        cookie = cookie,
        totalBytes = totalBytes,
        sourcePackage = packageName,
    )
  }

  private fun defaultUserAgent(ctx: Context): String =
      runCatching { WebSettings.getDefaultUserAgent(ctx) }.getOrDefault("")
}
