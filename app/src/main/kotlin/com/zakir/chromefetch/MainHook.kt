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
    if (param.packageName == DownloaderRouter.MODULE_PACKAGE ||
        param.packageName == "com.google.android.webview") {
      return
    }
    val pkgLoader = param.classLoader
    XposedApi.log("Package ready: ${param.packageName}")

    DownloadHook.init(pkgLoader, pkgLoader, null, param.packageName)

    if (!hookWindowAndroid(pkgLoader, pkgLoader, param.packageName)) {
      runCatching {
        val attach =
            Application::class.java.getDeclaredMethod("attach", Context::class.java).apply {
              isAccessible = true
            }
        attach.hookAfter { hookParam ->
          val baseCtx = hookParam.args.getOrNull(0) as? Context ?: return@hookAfter
          val app = hookParam.thisObjectOrNull as? Context ?: baseCtx
          val appLoader = app.classLoader ?: pkgLoader
          DownloadHook.init(appLoader, pkgLoader, app, param.packageName)
          hookWindowAndroid(appLoader, pkgLoader, param.packageName)
        }
      }
          .onFailure { XposedApi.log("Application.attach hook skipped for ${param.packageName}", it) }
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
            if (ctx is Activity) ctx.classLoader ?: primaryLoader else ctx.classLoader ?: primaryLoader
        DownloadHook.init(runtimeLoader, fallbackLoader, ctx, pkgName)
      }
    }
    XposedApi.log("Hooked WindowAndroid (${constructors.size} ctors) in $pkgName")
    return true
  }
}
