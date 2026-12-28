package com.example.piliplus

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.util.Log

private const val TAG = "Media3NetworkObserver"
private const val STABLE_MS = 500L

private fun NetworkCapabilities?.isValidated(): Boolean =
    this != null && hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

internal class Media3NetworkObserver(
    context: Context,
    private val handler: Handler,
    private val onHandover: (Long) -> Unit,
) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var callback: Callback? = null

    // start and stop run on the player handler, as do all callback state changes.
    fun start() {
        if (callback != null) return
        try {
            val manager = checkNotNull(connectivity)
            val next = Callback(manager, manager.validatedDefault())
            manager.registerDefaultNetworkCallback(next)
            callback = next
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not observe the default network", error)
        }
    }

    fun stop() {
        val previous = callback ?: return
        callback = null
        handler.removeCallbacks(previous)
        try {
            previous.manager.unregisterNetworkCallback(previous)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not unregister default network callback", error)
        }
    }

    private fun ConnectivityManager.validatedDefault(): Network? =
        activeNetwork?.takeIf { getNetworkCapabilities(it).isValidated() }

    private inner class Callback(
        val manager: ConnectivityManager,
        initial: Network?,
    ) : ConnectivityManager.NetworkCallback(), Runnable {
        private var availableAtNs = 0L
        private val state = Media3NetworkState(initial) { candidate ->
            handler.removeCallbacks(this)
            if (candidate != null) handler.postDelayed(this, STABLE_MS)
        }

        private fun validatedDefault(): Network? = try {
            manager.validatedDefault()
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not check default network", error)
            null
        }

        override fun onAvailable(network: Network) {
            val appearedAtNs = System.nanoTime()
            dispatch {
                // Requests opened during validation already use the new default network.
                availableAtNs = appearedAtNs
                // API 24–25 may send no capabilities callback after onAvailable.
                state.available(network, network == validatedDefault())
            }
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = dispatch {
            state.capabilities(network, caps.isValidated())
        }

        override fun onLost(network: Network) = dispatch { state.lost(network) }

        private fun dispatch(update: () -> Unit) {
            handler.post {
                if (callback === this) update()
            }
        }

        override fun run() {
            if (callback === this && state.confirm(validatedDefault())) onHandover(availableAtNs)
        }
    }
}

internal class Media3NetworkState<N : Any>(
    initialValidated: N?,
    private val onPendingChanged: (N?) -> Unit,
) {
    private var current = initialValidated
    private var baseline = initialValidated
    private var pending: N? = null
        set(value) {
            if (field == value) return
            field = value
            onPendingChanged(value)
        }

    fun available(network: N, validated: Boolean) {
        current = network
        capabilities(network, validated)
    }

    fun capabilities(network: N, validated: Boolean) {
        if (network != current) return
        pending = network.takeIf { validated && it != baseline }
    }

    fun lost(network: N) {
        if (network != current) return
        current = null
        baseline = null
        pending = null
    }

    fun confirm(validatedDefault: N?): Boolean {
        val candidate = pending ?: return false
        pending = null
        if (candidate != validatedDefault) return false
        baseline = candidate
        return true
    }
}
