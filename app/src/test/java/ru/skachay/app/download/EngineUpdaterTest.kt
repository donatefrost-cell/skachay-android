package ru.skachay.app.download

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.skachay.app.settings.EngineChannel
import ru.skachay.app.updates.ArchiveValidation
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EngineUpdaterTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun installsANewEngineOnlyAfterTheChecksumAndVersionMatch() {
        val engine = engineFile("2026.10.26")
        val update = engineBytes("2026.12.06")
        val updater = updater(release("2026.12.06", digest = sha256(update)), update)

        assertTrue(updater.update(EngineChannel.STABLE, engine, EngineUpdater.versionOf(engine)))
        assertEquals("2026.12.06", EngineUpdater.versionOf(engine))
        assertEquals(listOf("yt-dlp"), engine.parentFile!!.list()!!.toList())
    }

    @Test
    fun aSwappedFileIsRejectedAndTheWorkingEngineStays() {
        val engine = engineFile("2026.10.26")
        val before = engine.readBytes()
        val updater = updater(release("2026.12.06", digest = "a".repeat(64)), engineBytes("2026.12.06"))

        assertRejected { updater.update(EngineChannel.STABLE, engine, "2026.10.26") }
        assertTrue(before.contentEquals(engine.readBytes()))
        assertEquals(listOf("yt-dlp"), engine.parentFile!!.list()!!.toList())
    }

    @Test
    fun aFileFromAnotherVersionIsRejectedEvenWithAMatchingChecksum() {
        val engine = engineFile("2026.10.26")
        val older = engineBytes("2026.01.01")
        val updater = updater(release("2026.12.06", digest = sha256(older)), older)

        assertRejected { updater.update(EngineChannel.STABLE, engine, "2026.10.26") }
        assertEquals("2026.10.26", EngineUpdater.versionOf(engine))
    }

    @Test
    fun usesTheChecksumListWhenTheAssetHasNoDigest() {
        val engine = engineFile("2026.10.26")
        val update = engineBytes("2026.12.10.232943")
        val sums = "${"b".repeat(64)}  yt-dlp.exe\n${sha256(update)}  yt-dlp\n"
        val json = release("2026.12.10.232943", digest = null, repository = "yt-dlp/yt-dlp-nightly-builds", checksums = true)
        val updater =
            EngineUpdater(
                readText = { url, _ -> if (url.endsWith("/SHA2-256SUMS")) sums else json },
                downloadAsset = { _, target -> target.writeBytes(update) },
            )

        assertTrue(updater.update(EngineChannel.NIGHTLY, engine, "2026.10.26"))
        assertEquals("2026.12.10.232943", EngineUpdater.versionOf(engine))
    }

    @Test
    fun doesNothingWhenTheLatestIsAlreadyInstalled() {
        val engine = engineFile("2026.12.06")
        val updater =
            EngineUpdater(
                readText = { _, _ -> release("2026.12.06", digest = "c".repeat(64)) },
                downloadAsset = { _, _ -> fail("Nothing should be downloaded") },
            )

        assertFalse(updater.update(EngineChannel.STABLE, engine, "2026.12.06"))
    }

    @Test
    fun acceptsOnlyTheEngineOfTheChosenRepositoryAndTag() {
        val digest = "d".repeat(64)
        assertEquals("2026.12.06", EngineReleaseParser.parse(release("2026.12.06", digest), EngineChannel.STABLE)?.tag)
        // Stable channel must not take a nightly repository's file, and the other way round.
        assertNull(EngineReleaseParser.parse(release("2026.12.06", digest), EngineChannel.NIGHTLY))
        assertNull(EngineReleaseParser.parse(release("2026.12.06", digest, url = "https://evil.example/yt-dlp"), EngineChannel.STABLE))
        assertNull(EngineReleaseParser.parse(release("latest", digest), EngineChannel.STABLE))
        // Without any checksum there is nothing to compare against, so the release is not used.
        assertNull(EngineReleaseParser.parse(release("2026.12.06", digest = null), EngineChannel.STABLE))
        assertNull(EngineReleaseParser.parse("{", EngineChannel.STABLE))
    }

    @Test
    fun readsTheEngineLineFromTheChecksumList() {
        val hash = "E".repeat(64)
        assertEquals("e".repeat(64), EngineReleaseParser.checksumFor("${"1".repeat(64)}  yt-dlp_linux\n$hash *yt-dlp\n"))
        assertNull(EngineReleaseParser.checksumFor("${"1".repeat(64)}  yt-dlp.exe"))
    }

    private fun updater(
        json: String,
        file: ByteArray,
    ) = EngineUpdater(readText = { _, _ -> json }, downloadAsset = { _, target -> target.writeBytes(file) })

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("The update should have been rejected")
        } catch (_: EngineUpdateRejectedException) {
        }
    }

    private fun engineFile(version: String): File {
        val directory = folder.newFolder("engine")
        return File(directory, "yt-dlp").apply { writeBytes(engineBytes(version)) }
    }

    /** Like the real yt-dlp file: a shebang line followed by a zip archive with yt_dlp/version.py. */
    private fun engineBytes(version: String): ByteArray {
        val zip = ByteArrayOutputStream()
        ZipOutputStream(zip).use { archive ->
            archive.putNextEntry(ZipEntry("__main__.py"))
            archive.write("import yt_dlp\n".toByteArray())
            archive.putNextEntry(ZipEntry("yt_dlp/version.py"))
            archive.write("# Autogenerated\n\n__version__ = '$version'\n".toByteArray())
        }
        return "#!/usr/bin/env python3\n".toByteArray() + zip.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String {
        val file = folder.newFile()
        file.writeBytes(bytes)
        return ArchiveValidation.sha256(file)
    }

    private fun release(
        tag: String,
        digest: String?,
        repository: String = "yt-dlp/yt-dlp",
        checksums: Boolean = false,
        url: String = "https://github.com/$repository/releases/download/$tag/yt-dlp",
    ): String {
        val assets =
            JSONArray().put(
                JSONObject()
                    .put("name", "yt-dlp")
                    .put("browser_download_url", url)
                    .apply { if (digest != null) put("digest", "sha256:$digest") },
            )
        if (checksums) {
            assets.put(
                JSONObject()
                    .put("name", "SHA2-256SUMS")
                    .put("browser_download_url", "https://github.com/$repository/releases/download/$tag/SHA2-256SUMS"),
            )
        }
        return JSONObject()
            .put("tag_name", tag)
            .put("draft", false)
            .put("assets", assets)
            .toString()
    }
}
