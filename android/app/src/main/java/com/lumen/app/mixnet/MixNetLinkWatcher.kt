package com.lumen.app.mixnet

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Whether a Wi-Fi network and a mobile network are currently available. */
data class MixNetLinkState(val wifi: Boolean = false, val sim: Boolean = false)

/**
 * Watches Wi-Fi and mobile availability for the labels on the combined-mode button. It only
 * observes; the VPN service requests the networks itself while it runs.
 */
class MixNetLinkWatcher(context: Context) {

    private val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val _state = MutableStateFlow(MixNetLinkState())
    val state: StateFlow<MixNetLinkState> = _state.asStateFlow()

    // Networks currently up, one set per transport, so a Wi-Fi loss never reads as a SIM loss.
    private val wifiUp = HashSet<Network>()
    private val simUp = HashSet<Network>()

    private val wifiCallback = watch(NetworkCapabilities.TRANSPORT_WIFI, wifiUp) { up ->
        _state.value = _state.value.copy(wifi = up)
    }
    private val simCallback = watch(NetworkCapabilities.TRANSPORT_CELLULAR, simUp) { up ->
        _state.value = _state.value.copy(sim = up)
    }

    private fun watch(
        transport: Int,
        up: HashSet<Network>,
        onChange: (Boolean) -> Unit
    ): ConnectivityManager.NetworkCallback {
        val request = NetworkRequest.Builder()
            .addTransportType(transport)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val any = synchronized(up) { up.add(network); up.isNotEmpty() }
                onChange(any)
            }

            override fun onLost(network: Network) {
                val any = synchronized(up) { up.remove(network); up.isNotEmpty() }
                onChange(any)
            }
        }
        runCatching { cm.registerNetworkCallback(request, callback) }
        return callback
    }

    fun close() {
        runCatching { cm.unregisterNetworkCallback(wifiCallback) }
        runCatching { cm.unregisterNetworkCallback(simCallback) }
    }
}
