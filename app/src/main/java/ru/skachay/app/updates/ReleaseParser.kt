package ru.skachay.app.updates

import org.json.JSONException
import org.json.JSONObject
import java.net.URI
import java.net.URISyntaxException

data class ReleaseInfo(
    val tag: String,
    val versionCode: Int,
    val downloadUrl: String,
    val sha256: String,
    /** Size of the APK this phone will download, when the release lists it. */
    val sizeBytes: Long? = null,
    /** A few short «Что нового» lines from the release description. */
    val notes: List<String> = emptyList(),
)

object ReleaseParser {
    /** Universal APK. Versions up to 0.3.19 look only for this name, so every release must keep it. */
    const val UNIVERSAL_ASSET = "app-release.apk"
    private val SPLIT_ABIS = listOf("arm64-v8a", "armeabi-v7a")
    private val KNOWN_ASSETS = SPLIT_ABIS.map(::splitAsset) + UNIVERSAL_ASSET

    private fun splitAsset(abi: String): String = "app-$abi-release.apk"

    /** The APK built only for this phone's processor comes first; the universal APK is the fallback. */
    internal fun preferredAssets(supportedAbis: List<String>): List<String> =
        supportedAbis.filter { it in SPLIT_ABIS }.map(::splitAsset) + UNIVERSAL_ASSET

    fun parse(
        json: String,
        currentVersion: Int,
        supportedAbis: List<String> = emptyList(),
    ): ReleaseInfo? {
        if (json.toByteArray(Charsets.UTF_8).size > 262_144) return null
        return try {
            val release = JSONObject(json)
            if (release.get("draft") != false || release.get("prerelease") != false) return null
            val tag = release.get("tag_name") as? String ?: return null
            val version = versionCode(tag) ?: return null
            if (version <= currentVersion) return null
            val assets = release.getJSONArray("assets")
            if (assets.length() > 100) return null
            val notes = releaseNotes(release.optString("body"))
            val found = mutableMapOf<String, ReleaseInfo>()
            for (index in 0 until assets.length()) {
                val asset = assets.optJSONObject(index) ?: continue
                val name = asset.optString("name")
                if (name !in KNOWN_ASSETS || name in found) continue
                val url = asset.optString("browser_download_url")
                val digest = parseSha256(asset.optString("digest")) ?: continue
                val size = asset.optLong("size").takeIf { it > 0 }
                if (trustedUrl(url, tag, setOf(name))) found[name] = ReleaseInfo(tag, version, url, digest, size, notes)
            }
            preferredAssets(supportedAbis).firstNotNullOfOrNull(found::get)
        } catch (_: JSONException) {
            null
        }
    }

    fun versionCode(tag: String): Int? {
        val match = Regex("^v(\\d{1,4})\\.(\\d{1,3})(?:\\.(\\d{1,3}))?$").matchEntire(tag) ?: return null
        val major = match.groupValues[1].toLong()
        val minor = match.groupValues[2].toLong()
        val patch = match.groupValues[3].ifEmpty { "0" }.toLong()
        val value = major * 1_000_000 + minor * 1_000 + patch
        return value.toInt().takeIf { major <= 2099 && value in 1..2_100_000_000L }
    }

    internal fun stored(
        tag: String,
        url: String,
        digest: String?,
        currentVersion: Int,
        sizeBytes: Long? = null,
        notes: List<String> = emptyList(),
    ): ReleaseInfo? {
        val version = versionCode(tag) ?: return null
        val sha256 = parseSha256(digest) ?: return null
        return if (version > currentVersion && trustedUrl(url, tag, KNOWN_ASSETS.toSet())) {
            ReleaseInfo(tag, version, url, sha256, sizeBytes?.takeIf { it > 0 }, notes.take(MAX_NOTES))
        } else {
            null
        }
    }

    /**
     * The bullet points under «Что нового» in the release description, as plain text.
     * The description is written by the release workflow; it is shown as text only, never as markup or links.
     */
    internal fun releaseNotes(body: String?): List<String> {
        if (body.isNullOrBlank()) return emptyList()
        val lines = body.lineSequence().map { it.trim() }.toList()
        val start = lines.indexOfFirst { it.startsWith("#") && it.contains("Что нового", ignoreCase = true) }
        if (start < 0) return emptyList()
        return lines
            .drop(start + 1)
            .takeWhile { !it.startsWith("#") }
            .filter { it.startsWith("- ") || it.startsWith("* ") }
            .map { line ->
                line
                    .drop(2)
                    .replace("**", "")
                    .replace("`", "")
                    .trim()
                    .let { if (it.length > MAX_NOTE_LENGTH) it.take(MAX_NOTE_LENGTH - 1).trimEnd() + "…" else it }
            }.filter { it.isNotEmpty() }
            .take(MAX_NOTES)
    }

    internal const val MAX_NOTES = 5
    private const val MAX_NOTE_LENGTH = 160

    private fun parseSha256(value: String?): String? =
        value
            ?.removePrefix("sha256:")
            ?.takeIf { Regex("[A-Fa-f0-9]{64}").matches(it) }
            ?.lowercase()

    private fun trustedUrl(
        value: String,
        tag: String,
        names: Set<String>,
    ): Boolean {
        val uri =
            try {
                URI(value)
            } catch (_: URISyntaxException) {
                return false
            }
        return uri.scheme == "https" && uri.host == "github.com" && uri.port in listOf(-1, 443) && uri.userInfo == null &&
            names.any { uri.rawPath == "/donatefrost-cell/skachay-android/releases/download/$tag/$it" } &&
            uri.query == null && uri.fragment == null
    }
}
