package ru.skachay.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException

class DiagnosticPrivacyTest {
    @Test
    fun errorMessagesNeverIncludeExceptionContents() {
        val secret = "https://example.com/private?token=secret"
        val message = diagnosticError(DownloadProvider.INSTAGRAM, IllegalStateException(secret))
        assertFalse(message.contains(secret))
        assertFalse(message.contains("secret"))
        assertTrue(diagnosticError(DownloadProvider.YOUTUBE, UnknownHostException(secret)).contains("интернет"))
    }

    @Test
    fun youtubeErrorsExplainUnavailableFormatsStreamsAndServerFailures() {
        assertTrue(
            diagnosticError(DownloadProvider.YOUTUBE, IOException("Selected format unavailable"))
                .contains("формат", ignoreCase = true),
        )
        assertTrue(
            diagnosticError(DownloadProvider.YOUTUBE, IOException("No media file produced"))
                .contains("поток", ignoreCase = true),
        )
        assertTrue(
            diagnosticError(DownloadProvider.YOUTUBE, IOException("HTTP 503"))
                .contains("сервис", ignoreCase = true),
        )
        assertTrue(
            diagnosticError(DownloadProvider.YOUTUBE, IOException("HTTP Error 403"))
                .contains("поток", ignoreCase = true),
        )
        assertTrue(
            diagnosticError(DownloadProvider.YOUTUBE, IOException("Unsupported URL"))
                .contains("ссыл", ignoreCase = true),
        )
    }

    @Test
    fun platformRefusalsSayWhatToDoInstead() {
        val bot = "ERROR: [youtube] x: Sign in to confirm you\u2019re not a bot. This helps protect our community."
        assertTrue(diagnosticError(DownloadProvider.YOUTUBE, IOException(bot)).contains("VPN"))
        val gated = "ERROR: [Instagram] x: Instagram sent an empty media response. Check if this post is accessible"
        assertTrue(diagnosticError(DownloadProvider.INSTAGRAM, IOException(gated)).contains("без входа в аккаунт"))
        val private = "ERROR: This content is only available for registered users who follow this account"
        assertTrue(diagnosticError(DownloadProvider.INSTAGRAM, IOException(private)).contains("закрытый аккаунт"))
        val region = "ERROR: [TikTok] 1: Your IP address is blocked from accessing this post"
        assertTrue(diagnosticError(DownloadProvider.TIKTOK, IOException(region)).contains("в вашей стране"))
        val stale = "ERROR: Unsupported URL: https://www.tiktok.com/?_r=1"
        assertTrue(diagnosticError(DownloadProvider.TIKTOK, IOException(stale)).contains("устарела"))
    }

    @Test
    fun localEngineFailuresDoNotBlameTheServiceOrTheLink() {
        val engineFailure =
            IOException(
                "CANNOT LINK EXECUTABLE \"/system/bin/ndk_translation_program_runner_binfmt_misc_arm64\": " +
                    "\"/data/data/ru.skachay.app/no_backup/youtubedl-android/packages/ffmpeg/usr/lib/libandroid.so\" " +
                    "is for EM_AARCH64 (183) instead of EM_X86_64 (62)",
            )
        DownloadProvider.entries.forEach { provider ->
            val message = diagnosticError(provider, engineFailure)
            assertTrue(message, message.contains("движок", ignoreCase = true))
            assertFalse(message, message.contains("ссылк", ignoreCase = true))
        }
        assertTrue(
            diagnosticError(DownloadProvider.YOUTUBE, IOException("error while loading shared libraries: libpython3.11.so"))
                .contains("движок", ignoreCase = true),
        )
    }

    @Test
    fun storageFailuresExplainThatThePhoneIsFull() {
        listOf(
            IOException("Not enough free storage for download"),
            IOException("Not enough free storage to save to the gallery"),
            IOException("write failed: ENOSPC (No space left on device)"),
        ).forEach { error ->
            DownloadProvider.entries.forEach { provider ->
                val message = diagnosticError(provider, error)
                assertTrue(message, message.contains("места", ignoreCase = true))
            }
        }
    }

    @Test
    fun copiedLogRedactsSecretsAndHasAHardSizeLimit() {
        val entry =
            DiagnosticEntry(
                provider = DownloadProvider.INSTAGRAM,
                status = DiagnosticStatus.FAILED,
                lastError =
                    """
                    Cookie: session-secret; csrftoken=csrf-secret
                    Authorization: Bearer auth-secret
                    https://example.com/path?token=query-secret
                    """.trimIndent(),
                technicalDetails = "HTTP 403 https://cdn.example/video?signature=technical-secret",
                engineWarnings = listOf("authorization=header-secret&signature=signature-secret ".repeat(2_000)),
            )
        val log = diagnosticLog(listOf(entry))
        assertFalse(log.contains("session-secret"))
        assertFalse(log.contains("csrf-secret"))
        assertFalse(log.contains("auth-secret"))
        assertFalse(log.contains("query-secret"))
        assertFalse(log.contains("technical-secret"))
        assertFalse(log.contains("header-secret"))
        assertFalse(log.contains("signature-secret"))
        assertTrue(log.length <= MAX_DIAGNOSTIC_LOG_CHARS)
        assertTrue(log.contains("[скрыто]"))
    }

    @Test
    fun technicalSummaryIncludesCausesWithoutLeakingSignedUrls() {
        val summary = diagnosticTechnicalSummary(IOException("HTTP 403 https://cdn.example/video?signature=private"))

        assertTrue(summary.contains("IOException"))
        assertTrue(summary.contains("HTTP 403"))
        assertFalse(summary.contains("cdn.example"))
        assertFalse(summary.contains("private"))
    }
}
