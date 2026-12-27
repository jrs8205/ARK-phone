package org.jarsi.arkphone.voip

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.SystemClock
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** null means no usable default network for this UID. */
fun interface InboxNetwork {
    fun observe(listener: (Any?) -> Unit)
    fun nowMs(): Long = System.nanoTime() / 1_000_000L
}

class AndroidInboxNetwork @Inject constructor(@param:ApplicationContext private val context: Context) : InboxNetwork {
    override fun nowMs(): Long = SystemClock.elapsedRealtime()

    override fun observe(listener: (Any?) -> Unit) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null

            override fun onAvailable(network: Network) {
                current = network
                // From Q the initial blocked callback follows onAvailable even on a cached UID.
                if (Build.VERSION.SDK_INT < 29) listener(network)
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (network == current) listener(network.takeUnless { blocked })
            }

            override fun onLost(network: Network) {
                if (network != current) return
                current = null
                listener(null)
            }
        })
    }
}
