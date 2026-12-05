package com.zakir.chromefetch

import android.app.Activity
import android.app.Application
import android.content.Context
import com.zakir.chromefetch.config.DownloaderRouter
import com.zakir.chromefetch.hook.DownloadHook
import com.zakir.chromefetch.hook.XposedApi
import com.zakir.chromefetch.hook.hookAfter
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

class MainHook : XposedModule() {

  @Volatile private var isMainProcess = true

  override fun onModuleLoaded(param: ModuleLoadedParam) {
    XposedApi.install(this)
    isMainProcess = !param.processName.contains(':')
    if (isMainProcess) {
      XposedApi.log("Loaded module in main process ${param.processName}")
    }
  }

  override fun onPackageReady(param: PackageReadyParam) {
    if (!isMainProcess) return
    val pkg = param.packageName
    if (pkg == DownloaderRouter.MODULE_PACKAGE || pkg in DownloadHook.PROTECTED_SYSTEM_PACKAGES) {
      return
    }
    val pkgLoader = param.classLoader
    XposedApi.log("Package ready: $pkg")

    val hasChromium =
        runCatching { pkgLoader.loadClass("org.chromium.ui.base.WindowAndroid") }.getOrNull() != null

    DownloadHook.init(pkgLoader, pkgLoader, null, pkg)

    // Hook Application.attach() to obtain runtime Context (for non-Chromium apps as well as split
    // Chromium APKs where WindowAndroid loads after attach()).
    runCatching {
          val attach =
              Application::class.java.getDeclaredMethod("attach", Context::class.java).apply {
                isAccessible = true
              }
          attach.hookAfter { hookParam ->
            val baseCtx = hookParam.args.getOrNull(0) as? Context ?: return@hookAfter
            val app = hookParam.thisObjectOrNull as? Context ?: baseCtx
            val appLoader = app.classLoader ?: pkgLoader
            DownloadHook.init(appLoader, pkgLoader, app, pkg)
            if (!hasChromium) {
              DownloadHook.reportNonBrowserApp(app, pkg)
              hookWindowAndroid(appLoader, pkgLoader, pkg)
            }
          }
        }
        .onFailure { XposedApi.log("Application.attach hook skipped for $pkg", it) }

    if (hasChromium) {
      hookWindowAndroid(pkgLoader, pkgLoader, pkg)
    }
  }

  private fun hookWindowAndroid(
      primaryLoader: ClassLoader,
      fallbackLoader: ClassLoader,
      pkgName: String,
  ): Boolean {
    val windowAndroid =
        runCatching { primaryLoader.loadClass("org.chromium.ui.base.WindowAndroid") }.getOrNull()
            ?: runCatching { fallbackLoader.loadClass("org.chromium.ui.base.WindowAndroid") }
                .getOrNull()
            ?: return false

    val constructors =
        windowAndroid.declaredConstructors.filter {
          val first = it.parameterTypes.firstOrNull()
          first != null && Context::class.java.isAssignableFrom(first)
        }
    if (constructors.isEmpty()) return false

    constructors.forEach { ctor ->
      ctor.hookAfter { hookParam ->
        val ctx = hookParam.args.getOrNull(0) as? Context ?: return@hookAfter
        val runtimeLoader =
            if (ctx is Activity) ctx.classLoader ?: primaryLoader
            else ctx.classLoader ?: primaryLoader
        DownloadHook.init(runtimeLoader, fallbackLoader, ctx, pkgName)
      }
    }
    XposedApi.log("Hooked WindowAndroid (${constructors.size} ctors) in $pkgName")
    return true
  }
}
