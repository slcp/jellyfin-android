package org.jellyfin.mobile.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.mobile.data.entity.ServerEntity

/** One observation shared by the activity, services and workers. */
class WifiEndpointSelector(private val context: Context) {
    private val mutex = Mutex()
    private var initialized = false
    private val connectedSsid = MutableStateFlow<String?>(null)
    val wifi = connectedSsid.asStateFlow()

    suspend fun observe(refresh: Boolean, enabled: Boolean) = mutex.withLock {
        if (refresh || !initialized) {
            connectedSsid.value = if (enabled) detectSsid() else null
            initialized = true
        }
    }

    fun resolve(server: ServerEntity): String =
        selectEndpoint(server.hostname, server.localNetworkUrl, server.localNetworkSsid, connectedSsid.value)

    suspend fun detectSsid(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) return null

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) readConnectedWifi()
            else readLegacySsid()
        } catch (_: SecurityException) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun readLegacySsid(): String? {
        val wifi = context.getSystemService(WifiManager::class.java)
        return normalizeSsid(wifi?.connectionInfo?.ssid)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private suspend fun readConnectedWifi(): String? {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val networks = Channel<Pair<Network, String?>>(Channel.UNLIMITED)
        val callback = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val wifi = capabilities.transportInfo as? WifiInfo
                networks.trySend(network to normalizeSsid(wifi?.ssid))
            }

            override fun onLost(network: Network) {
                networks.trySend(network to null)
            }
        }
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        connectivity.registerNetworkCallback(request, callback)
        val observed = mutableMapOf<Network, String>()
        try {
            withTimeoutOrNull(350) {
                for ((network, name) in networks) {
                    if (name == null) observed.remove(network) else observed[network] = name
                }
            }
        } finally {
            connectivity.unregisterNetworkCallback(callback)
            networks.close()
        }
        return observed.values.distinct().singleOrNull()
    }
}

internal fun normalizeSsid(value: String?): String? =
    value?.removeSurrounding("\"")?.takeUnless { it.isEmpty() || it == WifiManager.UNKNOWN_SSID }

internal fun selectEndpoint(primary: String, local: String?, configuredSsid: String?, connectedSsid: String?): String =
    if (local != null && configuredSsid != null && connectedSsid == configuredSsid) local else primary
