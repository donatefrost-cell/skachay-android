package ru.skachay.app.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Socket

class YtDlpHostPolicyTest {
    @Test
    fun youtubeMediaCdnIsAllowedButHostLookalikesAreRejected() {
        assertTrue(YtDlpHostPolicy.isAllowedConnectHost(YOUTUBE_URL, "rr2---sn.googlevideo.com", 443))
        assertTrue(YtDlpHostPolicy.isAllowedConnectHost(YOUTUBE_URL, "www.youtube.com", 443))
        assertFalse(YtDlpHostPolicy.isAllowedConnectHost(YOUTUBE_URL, "youtube.com.evil.example", 443))
        assertFalse(YtDlpHostPolicy.isAllowedConnectHost(YOUTUBE_URL, "evilyoutube.com", 443))
        assertFalse(YtDlpHostPolicy.isAllowedConnectHost(YOUTUBE_URL, "googlevideo.com.evil.example", 443))
    }

    @Test
    fun youtubeEjsRemoteComponentHostsAreAllowedButLookalikesAreRejected() {
        assertTrue(YtDlpHostPolicy.isAllowedConnectHost(YOUTUBE_URL, "github.com", 443))
        assertTrue(YtDlpHostPolicy.isAllowedConnectHost(YOUTUBE_URL, "release-assets.githubusercontent.com", 443))
        assertFalse(YtDlpHostPolicy.isAllowedConnectHost(YOUTUBE_URL, "github.com.evil.example", 443))
        assertFalse(
            YtDlpHostPolicy.isAllowedConnectHost(YOUTUBE_URL, "release-assets.githubusercontent.com.evil.example", 443),
        )
        assertFalse(YtDlpHostPolicy.isAllowedConnectHost(INSTAGRAM_URL, "github.com", 443))
    }

    @Test
    fun proxyRejectsCleartextPortsAndUnsupportedSources() {
        assertFalse(YtDlpHostPolicy.isAllowedConnectHost(YOUTUBE_URL, "www.youtube.com", 80))
        assertFalse(YtDlpHostPolicy.isAllowedConnectHost("https://example.com/video", "example.com", 443))
    }

    @Test
    fun socialSourceCanOnlyReachItsKnownCdnDomains() {
        assertTrue(YtDlpHostPolicy.isAllowedConnectHost(INSTAGRAM_URL, "scontent.cdninstagram.com", 443))
        assertFalse(YtDlpHostPolicy.isAllowedConnectHost(INSTAGRAM_URL, "cdninstagram.com.evil.example", 443))
        assertFalse(YtDlpHostPolicy.isAllowedConnectHost(INSTAGRAM_URL, "evilyinstagram.com", 443))
    }

    @Test
    fun guardedProxyRejectsLoopbackAndHostLookalikeConnectRequests() {
        GuardedYtDlpProxy(YOUTUBE_URL).use { proxy ->
            val uri = java.net.URI(proxy.url)
            listOf("127.0.0.1:443", "youtube.com.evil.example:443").forEach { target ->
                val status = connect(uri.port, target, authorization = basic(uri.userInfo))
                assertTrue("unexpected proxy response for $target: $status", status.startsWith("HTTP/1.1 403"))
            }
        }
    }

    @Test
    fun guardedProxyServesOnlyTheEngineThatKnowsItsOneTimePassword() {
        GuardedYtDlpProxy(YOUTUBE_URL).use { proxy ->
            val uri = java.net.URI(proxy.url)
            assertTrue(uri.userInfo.substringAfter(':').length >= 32)
            // Another app on the phone: no password, or a guessed one. Even an allowed host is refused.
            listOf(null, basic("skachay:guess"), basic(uri.userInfo) + "x").forEach { authorization ->
                val status = connect(uri.port, "www.youtube.com:443", authorization)
                assertTrue("unexpected proxy response: $status", status.startsWith("HTTP/1.1 407"))
            }
        }
        GuardedYtDlpProxy(YOUTUBE_URL).use { first ->
            GuardedYtDlpProxy(YOUTUBE_URL).use { second ->
                assertFalse(java.net.URI(first.url).userInfo == java.net.URI(second.url).userInfo)
            }
        }
    }

    private fun basic(userInfo: String): String =
        "Basic " +
            java.util.Base64
                .getEncoder()
                .encodeToString(userInfo.toByteArray(Charsets.US_ASCII))

    private fun connect(
        port: Int,
        target: String,
        authorization: String?,
    ): String =
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 2_000
            OutputStreamWriter(socket.getOutputStream(), Charsets.US_ASCII).apply {
                write("CONNECT $target HTTP/1.1\r\nHost: $target\r\n")
                if (authorization != null) write("Proxy-Authorization: $authorization\r\n")
                write("\r\n")
                flush()
            }
            BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.US_ASCII)).readLine()
        }

    private companion object {
        const val YOUTUBE_URL = "https://www.youtube.com/watch?v=sample"
        const val INSTAGRAM_URL = "https://www.instagram.com/reel/sample/"
    }
}
