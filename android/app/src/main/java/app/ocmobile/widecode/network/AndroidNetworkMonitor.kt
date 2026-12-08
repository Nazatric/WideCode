package app.ocmobile.widecode.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the app believes about connectivity, in the shape the engine's `/api/recovery/network-state` expects. */
data class ConnectionSnapshot(
    val online: Boolean,
    val metered: Boolean?,
) {
    companion object {
        /** Metering is only meaningful while online; an offline device has no billing class. */
        fun of(online: Boolean, metered: Boolean?): ConnectionSnapshot =
            ConnectionSnapshot(online = online, metered = if (online) metered else null)

        val Unknown = ConnectionSnapshot(online = true, metered = null)
    }
}

/**
 * Watches the default network and publishes [ConnectionSnapshot]s.
 *
 * The engine pauses its backoff while the device is offline and does not burn attempts, so this monitor is the source
 * of truth for `POST /api/recovery/network-state`. `RecoveryWakeWorker` uses the same snapshot to decide whether a
 * scheduled retry is worth waking for.
 */
class AndroidNetworkMonitor(context: Context) {
    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val mutable = MutableStateFlow(ConnectionSnapshot.of(manager?.activeNetwork != null, null))
    val state: StateFlow<ConnectionSnapshot> = mutable.asStateFlow()

    private var callback: ConnectivityManager.NetworkCallback? = null

    /** Starts watching; safe to call twice. */
    fun start() {
        if (callback != null) return
        val cm = manager ?: return
        val listener = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mutable.value = ConnectionSnapshot.of(true, mutable.value.metered)
            }

            override fun onLost(network: Network) {
                mutable.value = ConnectionSnapshot.of(false, null)
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                mutable.value = ConnectionSnapshot.of(true, metered)
            }

            override fun onUnavailable() {
                mutable.value = ConnectionSnapshot.of(false, null)
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(listener) }
            .onSuccess { callback = listener }
            .onFailure { mutable.value = ConnectionSnapshot.of(false, null) }
    }

    /** Stops watching; safe to call when not started. */
    fun stop() {
        val listener = callback ?: return
        runCatching { manager?.unregisterNetworkCallback(listener) }
        callback = null
    }

    fun current(): ConnectionSnapshot = mutable.value
}
