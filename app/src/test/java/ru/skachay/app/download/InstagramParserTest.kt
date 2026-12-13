package ru.skachay.app.download

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.skachay.app.recipes.InstagramRecipe

class InstagramParserTest {
    @Test
    fun readsFieldsSpecifiedInTheRecipe() {
        val recipe = InstagramRecipe(videoField = "new_video")
        val media = InstagramParser.parse("""{"new_video":"https://cdn.example/video.mp4"}""", recipe = recipe)
        assertEquals("https://cdn.example/video.mp4", media.single().url)
    }

    @Test
    fun extractsAllItemsInMixedCarouselWithoutVideoThumbnails() {
        val html =
            """
            <script>
            {
              "edge_sidecar_to_children": {
                "edges": [
                  {"node": {"is_video": false, "display_url": "https:\/\/cdn.example\/photo.jpg?x=1\u0026y=2"}},
                  {"node": {"is_video": true, "display_url": "https:\/\/cdn.example\/cover.jpg", "video_url": "https:\/\/cdn.example\/video.mp4"}}
                ]
              }
            }
            </script>
            """.trimIndent()
        val media = InstagramParser.parse(html)
        assertEquals(listOf("https://cdn.example/photo.jpg?x=1&y=2", "https://cdn.example/video.mp4"), media.map { it.url })
        assertEquals(listOf(ResolvedMedia.Kind.IMAGE, ResolvedMedia.Kind.VIDEO), media.map { it.type })
    }

    @Test
    fun extractsDoubleEncodedVideoUrl() {
        val html = """<script>window.data = "{\"video_url\":\"https:\\/\\/cdn.example\\/video.mp4?a=1\\u0026b=2\"}";</script>"""
        val media = InstagramParser.parse(html)
        assertEquals("https://cdn.example/video.mp4?a=1&b=2", media.single().url)
        assertEquals(ResolvedMedia.Kind.VIDEO, media.single().type)
    }

    @Test
    fun usesOpenGraphImageWhenJsonIsAbsent() {
        val html = """<meta content="https://cdn.example/photo.jpg?a=1&amp;b=2" property="og:image">"""
        val media = InstagramParser.parse(html)
        assertEquals("https://cdn.example/photo.jpg?a=1&b=2", media.single().url)
    }

    @Test
    fun rejectsNonHttpMedia() {
        assertTrue(InstagramParser.parse("""{"video_url":"file:///data/private"}""").isEmpty())
    }

    @Test
    fun rejectsPrivateMediaAndUpgradesCleartextCdnLinksToHttps() {
        assertTrue(InstagramParser.parse("""{"video_url":"https://127.0.0.1/private.mp4"}""").isEmpty())
        assertEquals(
            "https://cdn.example/video.mp4",
            InstagramParser.parse("""{"video_url":"http://cdn.example/video.mp4"}""").single().url,
        )
    }

    @Test
    fun doesNotMistakeAReelCoverForTheVideo() {
        val html = "<meta property=\"og:image\" content=\"https://cdn.example/cover.png\">"
        assertTrue(InstagramParser.parse(html, requireVideo = true).isEmpty())
    }

    @Test
    fun readsTheVideoOfALoggedOutPostPage() {
        val html = polarisPage(video("https://cdn.example/reel.mp4", "https://cdn.example/reel-small.mp4"))
        val media = InstagramParser.parsePolaris(html, requireVideo = true)
        assertEquals(listOf(ResolvedMedia("https://cdn.example/reel.mp4", ResolvedMedia.Kind.VIDEO)), media)
    }

    @Test
    fun readsEveryCarouselItemAndTheLargestPicture() {
        val carousel =
            JSONObject()
                .put("media_type", 8)
                .put(
                    "carousel_media",
                    JSONArray()
                        .put(image("https://cdn.example/small.jpg" to 320, "https://cdn.example/big.jpg" to 1080))
                        .put(video("https://cdn.example/clip.mp4")),
                )
        val media = InstagramParser.parsePolaris(polarisPage(carousel))
        assertEquals(
            listOf(
                ResolvedMedia("https://cdn.example/big.jpg", ResolvedMedia.Kind.IMAGE),
                ResolvedMedia("https://cdn.example/clip.mp4", ResolvedMedia.Kind.VIDEO),
            ),
            media,
        )
    }

    @Test
    fun aVideoWithoutVersionsIsNotSavedAsItsCover() {
        val cover = image("https://cdn.example/cover.jpg" to 720).put("media_type", 2)
        assertTrue(InstagramParser.parsePolaris(polarisPage(cover)).isEmpty())
        val photo = image("https://cdn.example/photo.jpg" to 720)
        assertTrue(InstagramParser.parsePolaris(polarisPage(photo), requireVideo = true).isEmpty())
    }

    @Test
    fun rejectsUnsafePolarisAddressesAndPagesWithoutThePost() {
        assertTrue(InstagramParser.parsePolaris(polarisPage(video("http://127.0.0.1/clip.mp4"))).isEmpty())
        assertTrue(InstagramParser.parsePolaris("<script data-sjs>{\"require\":[]}</script>").isEmpty())
        assertTrue(InstagramParser.parsePolaris("<html>no scripts</html>").isEmpty())
    }

    private fun video(vararg urls: String): JSONObject =
        JSONObject()
            .put("media_type", 2)
            .put("video_versions", JSONArray(urls.map { JSONObject().put("type", 101).put("url", it) }))
            .put("image_versions2", JSONObject().put("candidates", JSONArray().put(JSONObject().put("url", "https://cdn.example/c.jpg"))))

    private fun image(vararg candidates: Pair<String, Int>): JSONObject =
        JSONObject()
            .put("media_type", 1)
            .put(
                "image_versions2",
                JSONObject().put(
                    "candidates",
                    JSONArray(candidates.map { (url, width) -> JSONObject().put("url", url).put("width", width).put("height", width) }),
                ),
            )

    // The shape of Instagram's logged-out page: the post sits deep inside a Relay cache entry of a data-sjs script.
    private fun polarisPage(product: JSONObject): String {
        val media = JSONObject().put("code", "X").put("if_not_gated_logged_out", product)
        val result = JSONObject().put("data", JSONObject().put("xig_polaris_media", media))
        val entry = JSONArray().put("key").put(JSONObject().put("__bbox", JSONObject().put("result", result)))
        val cache =
            JSONArray()
                .put("RelayPrefetchedStreamCache")
                .put("next")
                .put(JSONArray())
                .put(entry)
        val handle = JSONObject().put("__bbox", JSONObject().put("require", JSONArray().put(cache)))
        val root = JSONObject().put("require", JSONArray().put(JSONArray().put("ScheduledServerJS").put(JSONArray().put(handle))))
        return "<html><script type=\"application/json\" data-sjs>{\"other\":1}</script>" +
            "<script type=\"application/json\" data-content-len=\"1\" data-sjs>$root</script></html>"
    }
}
