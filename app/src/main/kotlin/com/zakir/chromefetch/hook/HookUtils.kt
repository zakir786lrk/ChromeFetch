package com.zakir.chromefetch.hook

import android.util.Log
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Method

typealias Unhook = XposedInterface.HookHandle

const val TAG = "ChromeFetch"

object XposedApi {
  @Volatile private var instance: XposedInterface? = null

  fun install(api: XposedInterface) {
    instance = api
  }

  fun require(): XposedInterface =
      instance ?: throw IllegalStateException("libxposed API is not attached")

  fun log(msg: String, thr: Throwable? = null) {
    if (thr == null) {
      Log.i(TAG, msg)
      instance?.log(Log.INFO, TAG, msg)
    } else {
      Log.e(TAG, msg, thr)
      instance?.log(Log.ERROR, TAG, msg, thr)
    }
  }
}

class HookParam internal constructor(private val chain: XposedInterface.Chain) {
  val args: MutableList<Any?> = ArrayList(chain.args)
  val thisObjectOrNull: Any? = chain.thisObject
  val thisObject: Any
    get() = chain.thisObject!!

  var result: Any? = null
    set(value) {
      field = value
      resultSet = true
    }

  private var resultSet = false

  internal fun hasResult(): Boolean = resultSet

  internal fun proceedOriginal(): Any? = chain.proceed()

  internal fun proceedWithArgs(): Any? = chain.proceed(args.toTypedArray())
}

fun Method.hookBefore(priority: Int = 50, hook: (HookParam) -> Unit): Unhook =
    XposedApi.require().hook(this).setPriority(priority).intercept { chain ->
      val param = HookParam(chain)
      try {
        hook(param)
      } catch (thr: Throwable) {
        XposedApi.log("hookBefore error in $name", thr)
      }
      if (param.hasResult()) param.result else param.proceedOriginal()
    }

fun Method.hookAfter(priority: Int = 50, hook: (HookParam) -> Unit): Unhook =
    XposedApi.require().hook(this).setPriority(priority).intercept { chain ->
      val param = HookParam(chain)
      param.result = chain.proceed()
      try {
        hook(param)
      } catch (thr: Throwable) {
        XposedApi.log("hookAfter error in $name", thr)
      }
      param.result
    }

fun Constructor<*>.hookAfter(priority: Int = 50, hook: (HookParam) -> Unit): Unhook =
    XposedApi.require().hook(this).setPriority(priority).intercept { chain ->
      val param = HookParam(chain)
      chain.proceed()
      try {
        hook(param)
      } catch (thr: Throwable) {
        XposedApi.log("ctor hookAfter error", thr)
      }
      null
    }

private const val R8_HEAD = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
private const val R8_TAIL = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

fun r8Rank(name: String): Int {
  val head = if (name.isEmpty()) -1 else R8_HEAD.indexOf(name[0])
  if (head < 0) return Int.MAX_VALUE
  if (name.length == 1) return head
  var value = 0L
  for (i in name.length - 1 downTo 1) {
    val digit = R8_TAIL.indexOf(name[i])
    if (digit < 0) return Int.MAX_VALUE
    value = value * R8_TAIL.length + digit
    if (value > Int.MAX_VALUE / R8_HEAD.length) return Int.MAX_VALUE
  }
  return ((value + 1) * R8_HEAD.length + head).toInt()
}

fun <T : Member> Iterable<T>.firstDeclared(): T? =
    filter { r8Rank(it.name) != Int.MAX_VALUE }.minByOrNull { r8Rank(it.name) }

fun findMethodOrNull(
    clz: Class<*>,
    findSuper: Boolean = false,
    condition: Method.() -> Boolean,
): Method? {
  var c: Class<*>? = clz
  while (c != null) {
    c.declaredMethods
        .firstOrNull { it.condition() }
        ?.let {
          it.isAccessible = true
          return it
        }
    c = if (findSuper) c.superclass else null
  }
  return null
}

fun findFieldOrNull(
    clz: Class<*>,
    findSuper: Boolean = false,
    condition: Field.() -> Boolean,
): Field? {
  var c: Class<*>? = clz
  while (c != null) {
    c.declaredFields
        .firstOrNull { it.condition() }
        ?.let {
          it.isAccessible = true
          return it
        }
    c = if (findSuper) c.superclass else null
  }
  return null
}
