package com.zakir.chromefetch.hook

import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Pair
import com.zakir.chromefetch.config.DownloadRequest
import com.zakir.chromefetch.config.DownloaderRouter
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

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
    val otrProfileId: String,
    val referrerUrl: String,
    val state: Int,
)

object DownloadHook {

  val PROTECTED_SYSTEM_PACKAGES =
      setOf(
          "android",
          "com.android.systemui",
          "com.android.providers.downloads",
          "com.android.providers.downloads.ui",
          "com.android.vending",
          "com.google.android.gms",
          "com.google.android.gsf",
          "com.android.packageinstaller",
          "com.google.android.packageinstaller",
          "com.miui.packageinstaller",
          "com.sec.android.app.samsungapps",
          "com.samsung.android.galaxyapps",
          "com.huawei.appmarket",
          "com.xiaomi.market",
          "com.android.updater",
          "com.google.android.webview",
      )

  @Volatile private var itemBridgeHooked = false
  @Volatile private var aggregatorHooked = false
  @Volatile private var controllerHooked = false
  @Volatile private var dmHooked = false
  @Volatile private var appContext: Context? = null
  @Volatile private var activityContext: WeakReference<Activity>? = null
  @Volatile private var packageName: String = ""
  @Volatile private var warmedUp = false
  @Volatile private var reportedScoped = false

  private val capturedItems = Collections.synchronizedMap(WeakHashMap<Any, CapturedItem>())
  private val seenKeys = Collections.synchronizedSet(LinkedHashSet<String>())
  private val cancelledKeys = Collections.synchronizedSet(HashSet<String>())
  private val recentUrls = ConcurrentHashMap<String, Long>()

  fun updateContext(ctx: Context?, pkg: String) {
    if (packageName.isEmpty()) packageName = pkg
    if (ctx == null) return
    val appCtx = ctx.applicationContext ?: ctx
    appContext = appCtx
    if (ctx is Activity) {
      activityContext = WeakReference(ctx)
    }
    if (!warmedUp) {
      warmedUp = true
      Thread { DownloaderRouter.warmup(appCtx) }.apply { isDaemon = true }.start()
    }
  }

  fun reportNonBrowserApp(ctx: Context, pkg: String) {
    if (reportedScoped || pkg in PROTECTED_SYSTEM_PACKAGES || pkg == DownloaderRouter.MODULE_PACKAGE) {
      return
    }
    reportedScoped = true
    val appCtx = ctx.applicationContext ?: ctx
    Thread {
          runCatching {
            val pm = appCtx.packageManager
            val label =
                runCatching {
                      @Suppress("DEPRECATION")
                      pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                    }
                    .getOrDefault(pkg)
            val bundle =
                android.os.Bundle().apply {
                  putString("package", pkg)
                  putString("label", label)
                }
            appCtx.contentResolver.call(
                Uri.parse(DownloaderRouter.AUTHORITY), "reportScopedApp", null, bundle)
          }
        }
        .apply { isDaemon = true }
        .start()
  }

  fun init(primaryLoader: ClassLoader, fallbackLoader: ClassLoader, ctx: Context?, pkg: String) {
    updateContext(ctx, pkg)
    if (!itemBridgeHooked) {
      itemBridgeHooked = hookOfflineItemBridge(primaryLoader, fallbackLoader)
    }
    if (!aggregatorHooked) {
      aggregatorHooked = hookOfflineContentAggregatorBridge(primaryLoader, fallbackLoader)
    }
    if (!controllerHooked) {
      controllerHooked = hookLegacyDownloadController(primaryLoader, fallbackLoader)
    }
    if (!dmHooked) {
      dmHooked = hookAndroidDownloadManager()
    }
  }

  private fun loadChromeClass(
      primaryLoader: ClassLoader,
      fallbackLoader: ClassLoader,
      name: String,
  ): Class<*>? =
      runCatching { primaryLoader.loadClass(name) }.getOrNull()
          ?: runCatching { fallbackLoader.loadClass(name) }.getOrNull()

  private fun currentLaunchContext(): Context? {
    val act = activityContext?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
    return act ?: appContext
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

  private fun hookOfflineItemBridge(
      primaryLoader: ClassLoader,
      fallbackLoader: ClassLoader,
  ): Boolean {
    val bridgeClass =
        loadChromeClass(
            primaryLoader,
            fallbackLoader,
            "org.chromium.components.offline_items_collection.bridges.OfflineItemBridge",
        )
            ?: return false

    val factory =
        findMethodOrNull(bridgeClass) {
          name == "createOfflineItemAndMaybeAddToList" && Modifier.isStatic(modifiers)
        }
            ?: return false

    val gurlClass = loadChromeClass(primaryLoader, fallbackLoader, "org.chromium.url.GURL")
    val paramTypes = factory.parameterTypes

    // Locate parameter offsets relative to GURL parameters so Chrome versions with shifted leading
    // or trailing fields keep resolving accurately.
    val gurlIndexes = paramTypes.indices.filter { gurlClass != null && paramTypes[it] == gurlClass }
    val urlIdx = gurlIndexes.getOrNull(0) ?: -1
    val origUrlIdx = gurlIndexes.getOrNull(1) ?: -1
    val referrerIdx = gurlIndexes.getOrNull(2) ?: -1
    val mimeIdx = if (urlIdx > 0 && paramTypes[urlIdx - 1] == String::class.java) urlIdx - 1 else -1

    val boolIndexes = paramTypes.indices.filter { paramTypes[it] == Boolean::class.java }
    val transientIdx = boolIndexes.getOrNull(0) ?: -1
    val suggestedIdx = boolIndexes.getOrNull(1) ?: -1
    val otrIdx =
        if (origUrlIdx >= 0 &&
            origUrlIdx + 1 < paramTypes.size &&
            paramTypes[origUrlIdx + 1] == Boolean::class.java) {
          origUrlIdx + 1
        } else {
          -1
        }
    val otrProfileIdx =
        if (origUrlIdx >= 0 &&
            origUrlIdx + 2 < paramTypes.size &&
            paramTypes[origUrlIdx + 2] == String::class.java) {
          origUrlIdx + 2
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
      val otrProfileId =
          if (otrProfileIdx >= 0) (args.getOrNull(otrProfileIdx) as? String ?: "") else ""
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
              otrProfileId = otrProfileId,
              referrerUrl = referrer,
              state = state,
          )
    }
    XposedApi.log("Hooked OfflineItemBridge in $packageName")
    return true
  }

  private fun hookOfflineContentAggregatorBridge(
      primaryLoader: ClassLoader,
      fallbackLoader: ClassLoader,
  ): Boolean {
    val bridgeClass =
        loadChromeClass(
            primaryLoader,
            fallbackLoader,
            "org.chromium.components.offline_items_collection.OfflineContentAggregatorBridge",
        )
            ?: return false

    val contentIdClass =
        loadChromeClass(
            primaryLoader,
            fallbackLoader,
            "org.chromium.components.offline_items_collection.ContentId",
        )
    val contentIdCtor: Constructor<*>? =
        contentIdClass?.declaredConstructors?.firstOrNull {
          it.parameterTypes.size == 2 &&
              it.parameterTypes[0] == String::class.java &&
              it.parameterTypes[1] == String::class.java
        }?.also { it.isAccessible = true }

    // Match cancel/remove only by explicit unobfuscated names to avoid calling pauseDownload under
    // R8; unobfuscated ACTION_DOWNLOAD_CANCEL broadcast guarantees cancellation regardless of R8.
    val removeMethod: Method? =
        if (contentIdClass != null) {
          findMethodOrNull(bridgeClass) {
            name == "removeItem" &&
                parameterTypes.size == 1 &&
                parameterTypes[0] == contentIdClass
          }
        } else null
    val cancelMethod: Method? =
        if (contentIdClass != null) {
          findMethodOrNull(bridgeClass) {
            name == "cancelDownload" &&
                parameterTypes.size == 1 &&
                parameterTypes[0] == contentIdClass
          }
        } else null

    var anyHooked = false

    // Active Chrome downloads enter Java via DownloadOfflineContentProvider -> onItemUpdated().
    val onItemUpdated =
        findMethodOrNull(bridgeClass) {
          name == "onItemUpdated" && parameterTypes.size == 2
        }
    if (onItemUpdated != null) {
      onItemUpdated.hookBefore { param ->
        val item = param.args.getOrNull(0) ?: return@hookBefore
        val bridge = param.thisObjectOrNull ?: return@hookBefore
        if (processOfflineItem(bridge, item, contentIdCtor, cancelMethod, removeMethod)) {
          param.result = null
        }
      }
      anyHooked = true
      XposedApi.log("Hooked OfflineContentAggregatorBridge.onItemUpdated in $packageName")
    }

    val onItemsAdded =
        findMethodOrNull(bridgeClass) {
          name == "onItemsAdded" && parameterTypes.size == 1
        }
    if (onItemsAdded != null) {
      onItemsAdded.hookBefore { param ->
        @Suppress("UNCHECKED_CAST")
        val items = param.args.getOrNull(0) as? MutableList<Any?> ?: return@hookBefore
        if (items.isEmpty()) return@hookBefore
        val bridge = param.thisObjectOrNull ?: return@hookBefore
        val iterator = items.iterator()
        while (iterator.hasNext()) {
          val item = iterator.next() ?: continue
          if (processOfflineItem(bridge, item, contentIdCtor, cancelMethod, removeMethod)) {
            iterator.remove()
          }
        }
        if (items.isEmpty()) {
          param.result = null
        }
      }
      anyHooked = true
      XposedApi.log("Hooked OfflineContentAggregatorBridge.onItemsAdded in $packageName")
    }

    return anyHooked
  }

  private fun processOfflineItem(
      bridge: Any,
      item: Any,
      contentIdCtor: Constructor<*>?,
      cancelMethod: Method?,
      removeMethod: Method?,
  ): Boolean {
    val captured = capturedItems[item] ?: extractItemFallback(item) ?: return false
    val ipcCtx = appContext ?: activityContext?.get() ?: return false
    val config = DownloaderRouter.fetchConfig(ipcCtx) ?: return false
    if (!config.enabled) return false
    if (!shouldIntercept(captured, config.minSizeMb)) return false

    val key = "${captured.nameSpace}:${captured.id}"
    if (!markSeen(key)) {
      // Suppress subsequent updates only for downloads we actually handed off and cancelled.
      return key in cancelledKeys
    }

    val targetUrl = captured.url.ifBlank { captured.originalUrl }
    markUrlRecent(targetUrl)
    val launchCtx = currentLaunchContext() ?: ipcCtx
    XposedApi.log(
        "Intercepted download '${captured.title}' ($targetUrl, target=${config.target})")
    val request =
        buildRequest(
            ipcCtx,
            targetUrl,
            captured.title,
            captured.mimeType,
            captured.referrerUrl,
            captured.totalSizeBytes,
        )
    val routed = DownloaderRouter.routeFromHook(launchCtx, ipcCtx, config, request)
    XposedApi.log("Route result=$routed cancelChrome=${config.cancelChromeDownload}")
    if (!routed || !config.cancelChromeDownload) return false

    cancelledKeys.add(key)
    cancelChromeDownload(
        ipcCtx, bridge, captured, contentIdCtor, cancelMethod, removeMethod)
    return true
  }

  private fun cancelChromeDownload(
      ctx: Context,
      bridge: Any,
      captured: CapturedItem,
      contentIdCtor: Constructor<*>?,
      cancelMethod: Method?,
      removeMethod: Method?,
  ) {
    Handler(Looper.getMainLooper()).post {
      if (contentIdCtor != null && (cancelMethod != null || removeMethod != null)) {
        val cid =
            runCatching { contentIdCtor.newInstance(captured.nameSpace, captured.id) }.getOrNull()
        if (cid != null) {
          runCatching { cancelMethod?.invoke(bridge, cid) }
          runCatching { removeMethod?.invoke(bridge, cid) }
        }
      }
      // Dispatch Chrome's own unobfuscated notification-cancel service intent as universal cancel.
      runCatching {
            val cancelIntent =
                Intent("org.chromium.chrome.browser.download.DOWNLOAD_CANCEL").apply {
                  setClassName(
                      packageName,
                      "org.chromium.chrome.browser.download.DownloadBroadcastManager",
                  )
                  putExtra(
                      "org.chromium.chrome.browser.download.DownloadContentId_Namespace",
                      captured.nameSpace,
                  )
                  putExtra("org.chromium.chrome.browser.download.DownloadContentId_Id", captured.id)
                  putExtra(
                      "org.chromium.chrome.browser.download.IS_OFF_THE_RECORD",
                      captured.isOffTheRecord,
                  )
                  if (captured.otrProfileId.isNotBlank()) {
                    putExtra(
                        "org.chromium.chrome.browser.download.OTR_PROFILE_ID",
                        captured.otrProfileId,
                    )
                  }
                }
            ctx.startService(cancelIntent)
          }
          .onFailure { XposedApi.log("DownloadBroadcastManager cancel skipped", it) }
    }
  }

  private fun extractItemFallback(item: Any): CapturedItem? {
    val cls = item::class.java
    val fields = cls.declaredFields.onEach { it.isAccessible = true }
    val title = fields.firstOrNull { it.name == "title" }?.get(item) as? String ?: return null
    val urlObj = fields.firstOrNull { it.name == "url" }?.get(item) ?: return null
    val origObj = fields.firstOrNull { it.name == "originalUrl" }?.get(item)
    val refObj = fields.firstOrNull { it.name == "referrerUrl" }?.get(item)
    val idObj = fields.firstOrNull { it.name == "id" }?.get(item)
    val ns =
        idObj?.let { obj ->
          obj::class.java.declaredFields.onEach { it.isAccessible = true }
              .firstOrNull { it.name == "namespace" }
              ?.get(obj) as? String
        }
            .orEmpty()
    val itemId =
        idObj?.let { obj ->
          obj::class.java.declaredFields.onEach { it.isAccessible = true }
              .firstOrNull { it.name == "id" }
              ?.get(obj) as? String
        }
            .orEmpty()
    val filter = fields.firstOrNull { it.name == "filter" }?.getInt(item) ?: 5
    val state = fields.firstOrNull { it.name == "state" }?.getInt(item) ?: 0
    val size = fields.firstOrNull { it.name == "totalSizeBytes" }?.getLong(item) ?: -1L
    val isTransient = fields.firstOrNull { it.name == "isTransient" }?.getBoolean(item) ?: false
    val isSuggested = fields.firstOrNull { it.name == "isSuggested" }?.getBoolean(item) ?: false
    val isOtr = fields.firstOrNull { it.name == "isOffTheRecord" }?.getBoolean(item) ?: false
    val otrProfileId = fields.firstOrNull { it.name == "otrProfileId" }?.get(item) as? String ?: ""
    val mimeType = fields.firstOrNull { it.name == "mimeType" }?.get(item) as? String ?: ""
    return CapturedItem(
        nameSpace = ns,
        id = itemId,
        title = title,
        filter = filter,
        isTransient = isTransient,
        isSuggested = isSuggested,
        totalSizeBytes = size,
        mimeType = mimeType,
        url = parseGurl(urlObj),
        originalUrl = parseGurl(origObj),
        isOffTheRecord = isOtr,
        otrProfileId = otrProfileId,
        referrerUrl = parseGurl(refObj),
        state = state,
    )
  }

  private fun hookLegacyDownloadController(
      primaryLoader: ClassLoader,
      fallbackLoader: ClassLoader,
  ): Boolean {
    val controllerClass =
        loadChromeClass(
            primaryLoader,
            fallbackLoader,
            "org.chromium.chrome.browser.download.DownloadController",
        )
            ?: return false

    val enqueue =
        findMethodOrNull(controllerClass) {
          name == "enqueueAndroidDownloadManagerRequest" && Modifier.isStatic(modifiers)
        }
            ?: return false

    enqueue.hookBefore { param ->
      val ipcCtx = appContext ?: activityContext?.get() ?: return@hookBefore
      val config = DownloaderRouter.fetchConfig(ipcCtx) ?: return@hookBefore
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
              userAgent = userAgent.ifBlank { chromeUserAgent(ipcCtx) },
              cookie = cookie,
              totalBytes = -1L,
              sourcePackage = packageName,
          )
      val launchCtx = currentLaunchContext() ?: ipcCtx
      markUrlRecent(url)
      if (DownloaderRouter.routeFromHook(launchCtx, ipcCtx, config, request) &&
          config.cancelChromeDownload) {
        param.result = null
      }
    }
    XposedApi.log("Hooked DownloadController.enqueueAndroidDownloadManagerRequest in $packageName")
    return true
  }

  private fun hookAndroidDownloadManager(): Boolean {
    val enqueue =
        findMethodOrNull(DownloadManager::class.java) {
          name == "enqueue" && parameterTypes.size == 1
        }
            ?: return false

    enqueue.hookBefore { param ->
      val dmReq = param.args.getOrNull(0) ?: return@hookBefore
      val dmObj = param.thisObjectOrNull
      val dmCtx =
          appContext
              ?: activityContext?.get()
              ?: extractDmContext(dmObj)
              ?: currentApplicationFallback()
              ?: return@hookBefore

      val pkg = packageName.ifBlank { dmCtx.packageName }
      if (pkg in PROTECTED_SYSTEM_PACKAGES || pkg == DownloaderRouter.MODULE_PACKAGE) {
        return@hookBefore
      }

      val config = DownloaderRouter.fetchConfig(dmCtx) ?: return@hookBefore
      if (!config.enabled || !config.interceptDownloadManager) return@hookBefore
      if (pkg in config.disabledDmPackages) return@hookBefore

      val reqFields = dmReq::class.java.declaredFields.onEach { it.isAccessible = true }
      val uri = reqFields.firstOrNull { it.name == "mUri" }?.get(dmReq) as? Uri ?: return@hookBefore
      val url = uri.toString()
      if (!url.startsWith("http://", ignoreCase = true) &&
          !url.startsWith("https://", ignoreCase = true)) {
        return@hookBefore
      }

      // Leave app-private asset/cache/OBB downloads to native DownloadManager so internal callers
      // expecting files under /Android/data/ or /Android/obb/ never break.
      val destUri = reqFields.firstOrNull { it.name == "mDestinationUri" }?.get(dmReq) as? Uri
      val destPath = destUri?.toString().orEmpty()
      if (destPath.contains("/Android/data/", ignoreCase = true) ||
          destPath.contains("/Android/obb/", ignoreCase = true)) {
        return@hookBefore
      }

      // Skip if the Chromium hook already routed this exact URL moments earlier.
      if (wasUrlSeenRecently(url)) return@hookBefore

      val title = (reqFields.firstOrNull { it.name == "mTitle" }?.get(dmReq) as? CharSequence)?.toString().orEmpty()
      val mimeType = reqFields.firstOrNull { it.name == "mMimeType" }?.get(dmReq) as? String ?: ""
      val destName = destUri?.lastPathSegment.orEmpty()
      val fileName = destName.ifBlank { title }

      var userAgent = ""
      var cookie = ""
      var referrer = ""
      @Suppress("UNCHECKED_CAST")
      val headers = reqFields.firstOrNull { it.name == "mRequestHeaders" }?.get(dmReq) as? List<Pair<String, String>>
      headers?.forEach { pair ->
        val k = pair.first ?: return@forEach
        val v = pair.second ?: return@forEach
        when {
          k.equals("User-Agent", ignoreCase = true) -> userAgent = v
          k.equals("Cookie", ignoreCase = true) -> cookie = v
          k.equals("Referer", ignoreCase = true) -> referrer = v
        }
      }

      val request =
          DownloadRequest(
              url = url,
              fileName = fileName,
              mimeType = mimeType,
              referrer = referrer,
              userAgent = userAgent,
              cookie = cookie,
              totalBytes = -1L,
              sourcePackage = pkg,
          )
      XposedApi.log("Intercepted DownloadManager.enqueue from $pkg: $url")
      markUrlRecent(url)
      val launchCtx = currentLaunchContext() ?: dmCtx
      if (DownloaderRouter.routeFromHook(launchCtx, dmCtx, config, request)) {
        // Return a valid positive synthetic ID so callers don't treat the handoff as a failure.
        param.result = System.currentTimeMillis()
      }
    }
    XposedApi.log("Hooked android.app.DownloadManager.enqueue in $packageName")
    return true
  }

  private fun extractDmContext(dm: Any?): Context? {
    if (dm == null) return null
    val field =
        dm::class.java.declaredFields.firstOrNull { it.name == "mContext" }?.apply {
          isAccessible = true
        }
    return runCatching { field?.get(dm) as? Context }.getOrNull()
  }

  private fun currentApplicationFallback(): Context? =
      runCatching {
            val cls = Class.forName("android.app.ActivityThread")
            cls.getDeclaredMethod("currentApplication").apply { isAccessible = true }.invoke(null)
                as? Context
          }
          .getOrNull()

  private fun markUrlRecent(url: String) {
    val now = System.currentTimeMillis()
    recentUrls[url] = now
    if (recentUrls.size > 64) {
      recentUrls.entries.removeIf { now - it.value > 5_000L }
    }
  }

  private fun wasUrlSeenRecently(url: String): Boolean {
    val prev = recentUrls[url] ?: return false
    return System.currentTimeMillis() - prev < 3_000L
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
        if (first != null) {
          seenKeys.remove(first)
          cancelledKeys.remove(first)
        }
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
  ): DownloadRequest {
    // Do NOT touch android.webkit.CookieManager / WebSettings inside Chrome: initializing Android
    // System WebView loads libwebviewchromium.so alongside Chrome's libchrome.so and crashes.
    return DownloadRequest(
        url = url,
        fileName = fileName,
        mimeType = mimeType,
        referrer = referrer,
        userAgent = chromeUserAgent(ctx),
        cookie = "",
        totalBytes = totalBytes,
        sourcePackage = packageName,
    )
  }

  private fun chromeUserAgent(ctx: Context): String {
    val chromeVer =
        runCatching {
              @Suppress("DEPRECATION")
              ctx.packageManager?.getPackageInfo(packageName, 0)?.versionName
            }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "131.0.0.0"
    return "Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}; K) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeVer Mobile Safari/537.36"
  }
}
