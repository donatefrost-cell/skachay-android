package ru.skachay.app.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class NetworkRequirementTest {
    @Test
    fun wifiOnlyRejectsMobileDataEvenWhenAWifiNetworkIsAlsoKnown() {
        // The old check accepted any Wi-Fi network in the list, so Android could still route the download over mobile data.
        assertEquals(NetworkWait.WIFI, NetworkRequirement.missing(wifiOnly = true, connected = true, setOf(Transport.CELLULAR)))
        assertEquals(
            NetworkWait.WIFI,
            NetworkRequirement.missing(wifiOnly = true, connected = true, setOf(Transport.VPN, Transport.CELLULAR)),
        )
    }

    @Test
    fun wifiOnlyAcceptsWifiEthernetAndVpnOverWifi() {
        assertEquals(NetworkWait.NONE, NetworkRequirement.missing(wifiOnly = true, connected = true, setOf(Transport.WIFI)))
        assertEquals(NetworkWait.NONE, NetworkRequirement.missing(wifiOnly = true, connected = true, setOf(Transport.ETHERNET)))
        assertEquals(
            NetworkWait.NONE,
            NetworkRequirement.missing(wifiOnly = true, connected = true, setOf(Transport.VPN, Transport.WIFI)),
        )
    }

    @Test
    fun anyConnectionIsEnoughWithoutWifiOnly() {
        assertEquals(NetworkWait.NONE, NetworkRequirement.missing(wifiOnly = false, connected = true, setOf(Transport.CELLULAR)))
        assertEquals(NetworkWait.NETWORK, NetworkRequirement.missing(wifiOnly = false, connected = false, emptySet()))
        assertEquals(NetworkWait.NETWORK, NetworkRequirement.missing(wifiOnly = true, connected = false, emptySet()))
    }

    @Test
    fun recognisesDroppedConnectionsFromOkHttpAndTheEngine() {
        assertTrue(NetworkRequirement.isNetworkFailure(UnknownHostException("youtube.com")))
        assertTrue(NetworkRequirement.isNetworkFailure(IOException("Range request failed", SocketTimeoutException("timeout"))))
        assertTrue(
            NetworkRequirement.isNetworkFailure(
                IOException(
                    "ERROR: [youtube] abc: Unable to download webpage: <urlopen error [Errno 7] No address associated with hostname>",
                ),
            ),
        )
        assertTrue(NetworkRequirement.isNetworkFailure(IOException("[Errno 101] Network is unreachable")))
    }

    @Test
    fun recognisesTheEngineLosingTheConnectionBehindTheLocalProxy() {
        // Exact text from an emulator run where Wi-Fi and mobile data were switched off mid-download.
        val engine =
            IOException(
                "WARNING: Unknown codec iamf.001.001.Opus\n" +
                    "ERROR: [download] Got error: <urlopen error Tunnel connection failed: 502 Bad Gateway>. Giving up after 2 retries",
            )
        assertTrue(NetworkRequirement.isNetworkFailure(engine))
        assertFalse(
            "A host the proxy refuses on purpose is not a network failure",
            NetworkRequirement.isNetworkFailure(IOException("ERROR: <urlopen error Tunnel connection failed: 403 Request Rejected>")),
        )
    }

    @Test
    fun ignoresASuppressedSelfUpdateFailure() {
        val content = IOException("ERROR: [youtube] abc: Video unavailable")
        content.addSuppressed(IOException("failed to update youtube-dl", java.net.UnknownHostException("api.github.com")))
        assertFalse(NetworkRequirement.isNetworkFailure(content))
    }

    @Test
    fun doesNotRetryCancellationsOrContentErrors() {
        assertFalse(NetworkRequirement.isNetworkFailure(InterruptedIOException("Download cancelled")))
        assertFalse(NetworkRequirement.isNetworkFailure(IOException("Selected format unavailable")))
        assertFalse(NetworkRequirement.isNetworkFailure(IOException("HTTP 403")))
        assertFalse(NetworkRequirement.isNetworkFailure(IOException("ERROR: [youtube] abc: Video unavailable")))
    }
}
