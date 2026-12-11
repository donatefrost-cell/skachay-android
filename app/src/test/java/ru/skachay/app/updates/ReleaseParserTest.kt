package ru.skachay.app.updates

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReleaseParserTest {
    private fun release(
        tag: String = "v1.2.3",
        url: String = "https://github.com/donatefrost-cell/skachay-android/releases/download/v1.2.3/app-release.apk",
        digest: String? = "sha256:" + "a".repeat(64),
    ): JSONObject {
        val asset = JSONObject().put("name", "app-release.apk").put("browser_download_url", url)
        digest?.let { asset.put("digest", it) }
        return JSONObject()
            .put("tag_name", tag)
            .put("draft", false)
            .put("prerelease", false)
            .put("assets", org.json.JSONArray().put(asset))
    }

    private fun splitRelease(vararg names: String): JSONObject {
        val assets = org.json.JSONArray()
        names.forEachIndexed { index, name ->
            assets.put(
                JSONObject()
                    .put("name", name)
                    .put("browser_download_url", "https://github.com/donatefrost-cell/skachay-android/releases/download/v1.2.3/$name")
                    .put("digest", "sha256:" + "${index + 1}".repeat(64)),
            )
        }
        return JSONObject()
            .put("tag_name", "v1.2.3")
            .put("draft", false)
            .put("prerelease", false)
            .put("assets", assets)
    }

    @Test
    fun picksTheApkBuiltForThePhonesProcessor() {
        val json = splitRelease("app-release.apk", "app-armeabi-v7a-release.apk", "app-arm64-v8a-release.apk").toString()

        val phone64 = ReleaseParser.parse(json, 1, listOf("arm64-v8a", "armeabi-v7a", "armeabi"))
        assertEquals(
            "https://github.com/donatefrost-cell/skachay-android/releases/download/v1.2.3/app-arm64-v8a-release.apk",
            phone64?.downloadUrl,
        )
        assertEquals("3".repeat(64), phone64?.sha256)

        val phone32 = ReleaseParser.parse(json, 1, listOf("armeabi-v7a", "armeabi"))
        assertEquals("2".repeat(64), phone32?.sha256)

        assertEquals("1".repeat(64), ReleaseParser.parse(json, 1, listOf("x86_64"))?.sha256)
        assertEquals("1".repeat(64), ReleaseParser.parse(json, 1)?.sha256)
    }

    @Test
    fun fallsBackToTheUniversalApkAndIgnoresUnknownAssets() {
        val onlyUniversal = splitRelease("app-release.apk").toString()
        assertEquals("1".repeat(64), ReleaseParser.parse(onlyUniversal, 1, listOf("arm64-v8a"))?.sha256)

        assertNull(ReleaseParser.parse(splitRelease("app-x86-release.apk", "skachay.apk").toString(), 1, listOf("x86")))
        val mismatched =
            splitRelease("app-arm64-v8a-release.apk").apply {
                getJSONArray("assets").getJSONObject(0).put(
                    "browser_download_url",
                    "https://github.com/donatefrost-cell/skachay-android/releases/download/v1.2.3/app-armeabi-v7a-release.apk",
                )
            }
        assertNull("The address must point to the asset with this name", ReleaseParser.parse(mismatched.toString(), 1, listOf("arm64-v8a")))
    }

    @Test
    fun storedSplitReleaseStaysTrusted() {
        val url = "https://github.com/donatefrost-cell/skachay-android/releases/download/v1.2.3/app-arm64-v8a-release.apk"
        assertEquals(url, ReleaseParser.stored("v1.2.3", url, "sha256:" + "b".repeat(64), currentVersion = 1)?.downloadUrl)
        assertNull(ReleaseParser.stored("v1.2.3", url.replace("arm64-v8a", "x86"), "sha256:" + "b".repeat(64), currentVersion = 1))
    }

    @Test
    fun acceptsOnlyNewerStableReleasesWithTheProjectApk() {
        val parsed = ReleaseParser.parse(release().toString(), currentVersion = 1_002_002)
        assertEquals("v1.2.3", parsed?.tag)
        assertEquals(1_002_003, parsed?.versionCode)
        assertEquals("a".repeat(64), parsed?.sha256)
        assertNull(ReleaseParser.parse(release().toString(), currentVersion = 1_002_003))
        assertNull(ReleaseParser.parse(release().put("prerelease", true).toString(), currentVersion = 1))
    }

    @Test
    fun rejectsUntrustedDownloadAddressesAndInvalidVersions() {
        assertNull(ReleaseParser.parse(release(url = "https://example.com/app-release.apk").toString(), currentVersion = 1))
        assertNull(ReleaseParser.parse(release(tag = "v1.1000").toString(), currentVersion = 1))
        assertNull(
            ReleaseParser.parse(
                release(url = "https://github.com/other/repo/releases/download/v1.2.3/app-release.apk").toString(),
                currentVersion = 1,
            ),
        )
        assertNull(ReleaseParser.parse(release(digest = null).toString(), currentVersion = 1))
        assertNull(ReleaseParser.parse(release(digest = "sha256:1234").toString(), currentVersion = 1))
    }

    @Test
    fun showsOnlyTheShortWhatsNewListAsPlainText() {
        val body =
            """
            ## Что нового

            - **Докачка** после обрыва связи
            * Код `R8` и APK под процессор
            Обычный абзац не попадает

            ## Как установить
            - Этот пункт уже не про новое
            """.trimIndent()

        assertEquals(listOf("Докачка после обрыва связи", "Код R8 и APK под процессор"), ReleaseParser.releaseNotes(body))
        assertEquals(emptyList<String>(), ReleaseParser.releaseNotes("- без заголовка"))
        assertEquals(emptyList<String>(), ReleaseParser.releaseNotes(null))
    }

    @Test
    fun keepsAtMostFiveShortNotes() {
        val body = "## Что нового\n" + (1..9).joinToString("\n") { "- " + "а".repeat(300) }

        val notes = ReleaseParser.releaseNotes(body)

        assertEquals(ReleaseParser.MAX_NOTES, notes.size)
        assertEquals(160, notes.first().length)
    }
}
