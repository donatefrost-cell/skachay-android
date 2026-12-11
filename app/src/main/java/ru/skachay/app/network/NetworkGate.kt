package ru.skachay.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import ru.skachay.app.queue.DownloadControl
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLException

/** What a download is waiting for before it may use the network. */
internal enum class NetworkWait { NONE, NETWORK, WIFI }

internal enum class Transport { WIFI, ETHERNET, CELLULAR, VPN, OTHER }

internal object NetworkRequirement {
    /**
     * A VPN reports the transports of the network it runs over, so Wi-Fi under a VPN still counts as Wi-Fi and
     * a VPN over mobile data does not.
     */
    fun missing(
        wifiOnly: Boolean,
        connected: Boolean,
        transports: Set<Transport>,
    ): NetworkWait =
        when {
            !connected -> NetworkWait.NETWORK
            wifiOnly && !unmeteredLocal(transports) -> NetworkWait.WIFI
            else -> NetworkWait.NONE
        }

    private fun unmeteredLocal(transports: Set<Transport>): Boolean =
        Transport.CELLULAR !in transports && (Transport.WIFI in transports || Transport.ETHERNET in transports)

    /**
     * Errors after which waiting for the connection and trying again can succeed. Only the cause chain counts:
     * a suppressed failure of the engine self-update says nothing about why the download itself stopped.
     */
    fun isNetworkFailure(error: Throwable): Boolean {
        var current: Throwable? = error
        val seen = mutableSetOf<Throwable>()
        while (current != null && seen.add(current)) {
            when (current) {
                is UnknownHostException, is ConnectException, is NoRouteToHostException,
                is SocketTimeoutException, is SocketException, is SSLException,
                -> return true
            }
            val message = current.message.orEmpty().lowercase(Locale.ROOT)
            if (NETWORK_MESSAGES.any(message::contains)) return true
            current = current.cause
        }
        return false
    }

    private val NETWORK_MESSAGES =
        listOf(
            "unable to download webpage",
            // yt-dlp reaches the internet through the app's CONNECT proxy, which answers 502/504 when it cannot connect.
            "tunnel connection failed: 502",
            "tunnel connection failed: 504",
            "urlopen error [errno",
            "urlopen error timed out",
            "unable to resolve host",
            "connection timed out",
            "temporary failure in name resolution",
            "failed to resolve",
            "name or service not known",
            "no address associated with hostname",
            "network is unreachable",
            "connection reset",
            "connection refused",
            "connection aborted",
            "timed out",
            "read timed out",
            "incompleteread",
            "remote end closed connection",
            "software caused connection abort",
            "broken pipe",
        )
}

/** Reads the default network and blocks a download until the network it needs is back. */
internal class NetworkGate(
    context: Context,
    private val pollMillis: Long = 1_000,
) {
    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)

    fun missing(wifiOnly: Boolean): NetworkWait {
        val network = manager.activeNetwork
        val capabilities = network?.let(manager::getNetworkCapabilities)
        val connected = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        return NetworkRequirement.missing(wifiOnly, connected, capabilities?.let(::transports).orEmpty())
    }

    fun vpnActive(): Boolean {
        val network = manager.activeNetwork ?: return false
        return manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }

    /**
     * Returns `true` once the network is usable, or `false` when [maxWaitMillis] passes first. A cancelled download
     * stops waiting with [InterruptedIOException].
     */
    fun await(
        wifiOnly: Boolean,
        control: DownloadControl,
        maxWaitMillis: Long,
        onWaiting: (NetworkWait) -> Unit,
    ): Boolean {
        val started = SystemClock.elapsedRealtime()
        var reported: NetworkWait? = null
        while (true) {
            if (control.isCancelled()) throw InterruptedIOException("Download cancelled")
            val missing = missing(wifiOnly)
            if (missing == NetworkWait.NONE) return true
            if (missing != reported) {
                reported = missing
                onWaiting(missing)
            }
            if (SystemClock.elapsedRealtime() - started >= maxWaitMillis) return false
            try {
                Thread.sleep(pollMillis)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Download interrupted").apply { initCause(interrupted) }
            }
        }
    }

    private fun transports(capabilities: NetworkCapabilities): Set<Transport> =
        buildSet {
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add(Transport.WIFI)
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add(Transport.ETHERNET)
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add(Transport.CELLULAR)
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add(Transport.VPN)
            if (isEmpty()) add(Transport.OTHER)
        }
}

/** Thrown inside a job so the service runs the same request again after the connection returns. */
internal class RetryAfterNetwork(
    cause: Throwable,
) : IOException("Retry after the network returns", cause)
