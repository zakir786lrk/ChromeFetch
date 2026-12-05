package com.zakir.chromefetch.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import cc.nanio.tug.core.model.TaskState
import cc.nanio.tug.core.store.TaskManager
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

data class NetworkSnapshot(val online: Boolean = true, val wifi: Boolean = true)

/** Pauses active downloads when Wi-Fi-only or offline constraints fail, resuming once restored. */
class NetworkPolicyController(
    context: Context,
    private val taskManager: TaskManager,
    private val wifiOnlyFlow: StateFlow<Boolean>,
    private val scope: CoroutineScope,
) {
  private val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
  private val _network = MutableStateFlow(currentSnapshot())
  private val pausedByPolicy = Collections.synchronizedSet(mutableSetOf<Long>())
  @Volatile private var started = false

  fun start() {
    if (started) return
    started = true
    _network.value = currentSnapshot()
    cm?.registerDefaultNetworkCallback(
        object : ConnectivityManager.NetworkCallback() {
          override fun onAvailable(network: Network) = refresh()

          override fun onLost(network: Network) = refresh()

          override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
              refresh()
        },
    )
    scope.launch {
      combine(_network.asStateFlow(), wifiOnlyFlow) { net, wifiOnly -> net to wifiOnly }
          .distinctUntilChanged()
          .collect { (net, wifiOnly) -> applyPolicy(net, wifiOnly) }
    }
  }

  private fun refresh() {
    _network.value = currentSnapshot()
  }

  private fun currentSnapshot(): NetworkSnapshot {
    val active = cm?.activeNetwork ?: return NetworkSnapshot(online = false, wifi = false)
    val caps = cm.getNetworkCapabilities(active) ?: return NetworkSnapshot(online = false, wifi = false)
    // Do not gate on NET_CAPABILITY_VALIDATED: VPNs, Private DNS, and cellular transitions can
    // briefly lag validation and falsely pause newly queued downloads.
    val online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    val wifi =
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    return NetworkSnapshot(online = online, wifi = wifi)
  }

  private suspend fun applyPolicy(net: NetworkSnapshot, wifiOnly: Boolean) {
    val allowed = net.online && (!wifiOnly || net.wifi)
    if (!allowed) {
      val toPause =
          taskManager.tasks.value.filter {
            it.state == TaskState.Downloading || it.state == TaskState.Queued
          }
      toPause.forEach { task ->
        pausedByPolicy.add(task.id)
        runCatching { taskManager.pause(task.id) }
      }
    } else {
      val toResume =
          synchronized(pausedByPolicy) {
            pausedByPolicy.toList().also { pausedByPolicy.clear() }
          }
      toResume.forEach { id -> runCatching { taskManager.resume(id) } }
    }
  }
}
