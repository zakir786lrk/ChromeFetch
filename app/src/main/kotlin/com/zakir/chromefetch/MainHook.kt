package com.zakir.chromefetch

import android.content.Context
import com.zakir.chromefetch.config.DownloaderRouter
import com.zakir.chromefetch.hook.DownloadHook
import com.zakir.chromefetch.hook.XposedApi
import com.zakir.chromefetch.hook.hookAfter
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

class MainHook : XposedModule() {

  override fun onModuleLoaded(param: ModuleLoadedParam) {
    XposedApi.install(this)
  }

  override fun onPackageReady(param: PackageReadyParam) {
    if (param.packageName == DownloaderRouter.MODULE_PACKAGE) return
    val classLoader = param.classLoader
    val windowAndroid =
        runCatching { classLoader.loadClass("org.chromium.ui.base.WindowAndroid") }.getOrNull()
            ?: return
    val constructors =
        windowAndroid.declaredConstructors.filter {
          val first = it.parameterTypes.firstOrNull()
          first != null && Context::class.java.isAssignableFrom(first)
        }
    constructors.forEach { ctor ->
      ctor.hookAfter { hookParam ->
        val ctx = hookParam.args.getOrNull(0) as? Context ?: return@hookAfter
        DownloadHook.init(classLoader, ctx, param.packageName)
      }
    }
  }
}
