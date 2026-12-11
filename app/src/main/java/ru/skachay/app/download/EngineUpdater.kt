package ru.skachay.app.download

import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import ru.skachay.app.network.UrlNetworkPolicy
import ru.skachay.app.network.readUtf8Bounded
import ru.skachay.app.settings.EngineChannel
import ru.skachay.app.updates.ArchiveValidation
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/** The downloaded engine did not match what its release promised; nothing was installed. */
internal class EngineUpdateRejectedException(
    message: String,
) : IOException(message)

internal data class EngineRelease(
    val tag: String,
    val downloadUrl: String,
    /** SHA-256 that GitHub lists for the asset, when the release has it. */
    val sha256: String?,
    /** The release's SHA2-256SUMS file, used when the asset itself carries no digest. */
    val checksumsUrl: String?,
)

/**
 * Reads a yt-dlp release description from the GitHub API.
 *
 * Only the `yt-dlp` asset of the expected repository and tag is accepted, and only with a checksum to compare against.
 */
internal object EngineReleaseParser {
    const val ASSET = "yt-dlp"
    const val CHECKSUMS = "SHA2-256SUMS"
    const val MAX_JSON_BYTES = 512 * 1024
    private val TAG = Regex("""^\d{4}\.\d{2}\.\d{2}(?:\.\d{1,6})?$""")
    private val SHA256 = Regex("[A-Fa-f0-9]{64}")

    fun repository(channel: EngineChannel): String =
        when (channel) {
            EngineChannel.STABLE -> "yt-dlp/yt-dlp"
            EngineChannel.NIGHTLY -> "yt-dlp/yt-dlp-nightly-builds"
        }

    fun apiUrl(channel: EngineChannel): String = "https://api.github.com/repos/${repository(channel)}/releases/latest"

    fun parse(
        json: String,
        channel: EngineChannel,
    ): EngineRelease? {
        if (json.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) return null
        return try {
            val release = JSONObject(json)
            if (release.optBoolean("draft", true)) return null
            val tag = release.optString("tag_name").takeIf { TAG.matches(it) } ?: return null
            val assets = release.getJSONArray("assets")
            if (assets.length() > 200) return null
            var engine: Pair<String, String?>? = null
            var checksums: String? = null
            for (index in 0 until assets.length()) {
                val asset = assets.optJSONObject(index) ?: continue
                val name = asset.optString("name")
                val url = asset.optString("browser_download_url")
                if (!trustedUrl(url, channel, tag, name)) continue
                when (name) {
                    ASSET -> {
                        engine = url to
                            asset
                                .optString("digest")
                                .removePrefix("sha256:")
                                .takeIf { SHA256.matches(it) }
                                ?.lowercase()
                    }

                    CHECKSUMS -> {
                        checksums = url
                    }
                }
            }
            val (url, digest) = engine ?: return null
            if (digest == null && checksums == null) return null
            EngineRelease(tag, url, digest, checksums)
        } catch (_: JSONException) {
            null
        }
    }

    /** The checksum of the `yt-dlp` file in a SHA2-256SUMS listing («<hex>  <name>» per line). */
    fun checksumFor(listing: String): String? =
        listing.lineSequence().firstNotNullOfOrNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size == 2 && parts[1].removePrefix("*") == ASSET && SHA256.matches(parts[0])) parts[0].lowercase() else null
        }

    private fun trustedUrl(
        value: String,
        channel: EngineChannel,
        tag: String,
        name: String,
    ): Boolean {
        val uri =
            try {
                URI(value)
            } catch (_: URISyntaxException) {
                return false
            }
        return uri.scheme == "https" && uri.host == "github.com" && uri.port in listOf(-1, 443) && uri.userInfo == null &&
            uri.rawPath == "/${repository(channel)}/releases/download/$tag/$name" && uri.query == null && uri.fragment == null
    }
}

/**
 * Installs a new yt-dlp only after its SHA-256 matches the release and the archive reports the same version as the tag.
 *
 * The engine is executable code that runs every download, so a corrupted or swapped file must never replace a working one.
 */
internal class EngineUpdater(
    private val readText: (url: String, maxBytes: Int) -> String? = ::readGithubText,
    private val downloadAsset: (url: String, target: File) -> Unit = ::downloadGithubAsset,
) {
    /** Returns true when a new engine was installed, false when [installedVersion] is already the latest. */
    fun update(
        channel: EngineChannel,
        engine: File,
        installedVersion: String?,
    ): Boolean {
        val json =
            readText(EngineReleaseParser.apiUrl(channel), EngineReleaseParser.MAX_JSON_BYTES)
                ?: throw IOException("Engine release information is unavailable")
        val release = EngineReleaseParser.parse(json, channel) ?: throw EngineUpdateRejectedException("Engine release is not trusted")
        if (installedVersion == release.tag) return false
        val expected =
            release.sha256
                ?: release.checksumsUrl
                    ?.let { readText(it, MAX_CHECKSUMS_BYTES) }
                    ?.let(EngineReleaseParser::checksumFor)
                ?: throw EngineUpdateRejectedException("Engine checksum is unavailable")
        val directory = engine.parentFile ?: throw IOException("Engine folder is missing")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not create engine folder")
        val temporary = File(directory, "yt-dlp-update.tmp")
        try {
            downloadAsset(release.downloadUrl, temporary)
            if (!ArchiveValidation.matchesSha256(ArchiveValidation.sha256(temporary), expected)) {
                throw EngineUpdateRejectedException("Engine checksum does not match")
            }
            if (versionOf(temporary) != release.tag) throw EngineUpdateRejectedException("Engine version does not match its release")
            Files.move(temporary.toPath(), engine.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return true
        } finally {
            temporary.delete()
        }
    }

    companion object {
        private const val MAX_CHECKSUMS_BYTES = 64 * 1024
        private val VERSION = Regex("""^__version__\s*=\s*['"](\d{4}\.\d{2}\.\d{2}(?:\.\d{1,6})?)['"]""")

        private const val MAX_PREFIX_BYTES = 4_096
        private const val MAX_VERSION_FILE_BYTES = 16_384
        private val LOCAL_HEADER = byteArrayOf(0x50, 0x4b, 0x03, 0x04)

        /**
         * The full version written in the engine's `yt_dlp/version.py`, or null for a file that is not a yt-dlp archive.
         *
         * The engine is a shebang line followed by zip data. Android's ZipFile refuses such a file, so the entries are
         * read as a stream starting at the first zip header instead.
         */
        fun versionOf(engine: File): String? =
            try {
                engine.inputStream().buffered().use { input ->
                    input.mark(MAX_PREFIX_BYTES)
                    val head = ByteArray(MAX_PREFIX_BYTES)
                    val read = input.readNBytesCompat(head)
                    val start =
                        (0..read - LOCAL_HEADER.size).firstOrNull { offset ->
                            LOCAL_HEADER.indices.all {
                                head[offset + it] ==
                                    LOCAL_HEADER[it]
                            }
                        }
                            ?: return null
                    input.reset()
                    input.skipFully(start.toLong())
                    ZipInputStream(input).use { zip ->
                        generateSequence { zip.nextEntry }.firstOrNull { it.name == "yt_dlp/version.py" } ?: return null
                        val text = ByteArray(MAX_VERSION_FILE_BYTES)
                        val size = zip.readNBytesCompat(text)
                        String(text, 0, size, Charsets.UTF_8)
                            .lineSequence()
                            .take(12)
                            .mapNotNull { VERSION.find(it.trim())?.groupValues?.get(1) }
                            .firstOrNull()
                    }
                }
            } catch (_: ZipException) {
                null
            } catch (_: IOException) {
                null
            }

        private fun InputStream.readNBytesCompat(buffer: ByteArray): Int {
            var total = 0
            while (total < buffer.size) {
                val count = read(buffer, total, buffer.size - total)
                if (count < 0) break
                total += count
            }
            return total
        }

        private fun InputStream.skipFully(count: Long) {
            var left = count
            while (left > 0) {
                val skipped = skip(left)
                if (skipped <= 0) throw IOException("Unexpected end of engine file")
                left -= skipped
            }
        }

        private fun readGithubText(
            url: String,
            maxBytes: Int,
        ): String? {
            val client =
                UrlNetworkPolicy.publicHttpsClient(
                    callTimeoutSeconds = 30,
                    allowedRedirectHostSuffixes = setOf("github.com", "githubusercontent.com"),
                )
            val request =
                Request
                    .Builder()
                    .url(url)
                    .header("User-Agent", "Skachay Android")
                    .header("Accept", "application/vnd.github+json")
                    .build()
            return client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null else response.body.readUtf8Bounded(maxBytes)
            }
        }

        private fun downloadGithubAsset(
            url: String,
            target: File,
        ) {
            val client =
                UrlNetworkPolicy.publicHttpsClient(
                    callTimeoutSeconds = 10 * 60,
                    allowedRedirectHostSuffixes = setOf("github.com", "githubusercontent.com"),
                )
            DirectDownloader(client).download(url, target, connections = 1)
        }
    }
}
