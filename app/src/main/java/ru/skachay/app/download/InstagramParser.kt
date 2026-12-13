package ru.skachay.app.download

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import ru.skachay.app.network.UrlNetworkPolicy
import ru.skachay.app.recipes.InstagramRecipe
import ru.skachay.app.recipes.RecipeRegistry

object InstagramParser {
    /**
     * Reads a logged-out post page that was requested like a desktop browser. Instagram embeds the post in a `data-sjs`
     * script as `xig_polaris_media.if_not_gated_logged_out` (the same data yt-dlp reads): video versions, image
     * candidates and carousel children. Returns all items of the post, or nothing if any of them is unusable.
     */
    fun parsePolaris(
        html: String,
        requireVideo: Boolean = false,
    ): List<ResolvedMedia> {
        for (script in sjsScripts(html)) {
            if (!script.contains(POLARIS_KEY)) continue
            val root =
                try {
                    JSONObject(script)
                } catch (_: JSONException) {
                    continue
                }
            val product = findPolaris(root, depth = 0) ?: continue
            val items = polarisItems(product)
            if (items.isEmpty()) continue
            return if (requireVideo && items.none { it.type == ResolvedMedia.Kind.VIDEO }) emptyList() else items
        }
        return emptyList()
    }

    private fun sjsScripts(html: String): Sequence<String> =
        sequence {
            var from = 0
            while (true) {
                val marker = html.indexOf(SJS_MARKER, from)
                if (marker < 0) return@sequence
                val tagEnd = html.indexOf('>', marker)
                if (tagEnd < 0) return@sequence
                val end = html.indexOf("</script>", tagEnd)
                if (end < 0) return@sequence
                if (end - tagEnd <= MAX_SCRIPT_CHARS) yield(html.substring(tagEnd + 1, end))
                from = end
            }
        }

    private fun findPolaris(
        value: Any?,
        depth: Int,
    ): JSONObject? {
        if (depth > MAX_JSON_DEPTH) return null
        when (value) {
            is JSONObject -> {
                value.optJSONObject(POLARIS_KEY)?.optJSONObject("if_not_gated_logged_out")?.let { return it }
                for (key in value.keys()) findPolaris(value.opt(key), depth + 1)?.let { return it }
            }

            is JSONArray -> {
                for (index in 0 until value.length()) findPolaris(value.opt(index), depth + 1)?.let { return it }
            }
        }
        return null
    }

    private fun polarisItems(product: JSONObject): List<ResolvedMedia> {
        val carousel = product.optJSONArray("carousel_media")
        val nodes =
            if (carousel != null && carousel.length() > 0) {
                (0 until minOf(carousel.length(), MAX_CAROUSEL_ITEMS)).map { carousel.optJSONObject(it) ?: return emptyList() }
            } else {
                listOf(product)
            }
        return nodes.map { polarisItem(it) ?: return emptyList() }
    }

    private fun polarisItem(node: JSONObject): ResolvedMedia? {
        val videos = node.optJSONArray("video_versions")
        if (videos != null && videos.length() > 0) {
            // Instagram lists the best version first; prefer a larger one when sizes are given.
            val best = largest(videos) ?: return null
            return media(best.optString("url"), ResolvedMedia.Kind.VIDEO)
        }
        // A video whose versions are missing must not turn into its cover picture.
        if (node.optInt("media_type") == VIDEO_MEDIA_TYPE) return null
        val candidates = node.optJSONObject("image_versions2")?.optJSONArray("candidates") ?: return null
        val best = largest(candidates) ?: return null
        return media(best.optString("url"), ResolvedMedia.Kind.IMAGE)
    }

    private fun largest(versions: JSONArray): JSONObject? {
        var best: JSONObject? = null
        var bestArea = -1L
        for (index in 0 until versions.length()) {
            val version = versions.optJSONObject(index) ?: continue
            if (version.optString("url").isEmpty()) continue
            val area = version.optLong("width") * version.optLong("height")
            if (area > bestArea) {
                best = version
                bestArea = area
            }
        }
        return best
    }

    fun parse(
        html: String,
        requireVideo: Boolean = false,
        recipe: InstagramRecipe = RecipeRegistry.current.instagram,
    ): List<ResolvedMedia> {
        val items = parseContent(html, recipe)
        return if (requireVideo && items.none { it.type == ResolvedMedia.Kind.VIDEO }) emptyList() else items
    }

    private fun parseContent(
        html: String,
        recipe: InstagramRecipe,
    ): List<ResolvedMedia> {
        val layers = mutableListOf(html.replace("&amp;", "&").replace("&quot;", "\""))
        repeat(3) { layers.add(unescapeLayer(layers.last())) }
        for (layer in layers) {
            val carousel = carousel(layer, recipe)
            if (carousel != null) return carousel
        }
        for (layer in layers) {
            field(layer, recipe.videoField)?.let { media(it, ResolvedMedia.Kind.VIDEO) }?.let { return listOf(it) }
        }
        for (layer in layers) {
            field(layer, recipe.imageField)?.let { media(it, ResolvedMedia.Kind.IMAGE) }?.let { return listOf(it) }
        }
        return openGraph(layers.first(), recipe)
    }

    private fun carousel(
        text: String,
        recipe: InstagramRecipe,
    ): List<ResolvedMedia>? {
        val marker = Regex("\"${recipe.carouselField}\"\\s*:\\s*").find(text) ?: return null
        val start = marker.range.last + 1
        if (start >= text.length || text[start] != '{') return null
        val json = balancedObject(text, start) ?: return null
        val objectValue =
            try {
                JSONObject(json)
            } catch (_: JSONException) {
                return null
            }
        val edges = objectValue.optJSONArray("edges") ?: return null
        val result = ArrayList<ResolvedMedia>()
        for (index in 0 until edges.length()) {
            val edge = edges.optJSONObject(index) ?: return emptyList()
            val node = edge.optJSONObject("node") ?: return emptyList()
            val video = node.optBoolean("is_video") || node.optString("__typename") == "GraphVideo"
            val kind = if (video) ResolvedMedia.Kind.VIDEO else ResolvedMedia.Kind.IMAGE
            val key = if (video) recipe.videoField else recipe.imageField
            val item = media(node.optString(key), kind) ?: return emptyList()
            result.add(item)
        }
        return result.takeIf { it.isNotEmpty() }
    }

    private fun balancedObject(
        text: String,
        start: Int,
    ): String? {
        var depth = 0
        var quoted = false
        var escaped = false
        for (index in start until text.length) {
            val char = text[index]
            if (quoted) {
                if (escaped) {
                    escaped = false
                } else if (char == '\\') {
                    escaped = true
                } else if (char == '"') {
                    quoted = false
                }
            } else {
                if (char == '"') {
                    quoted = true
                } else if (char == '{') {
                    depth++
                } else if (char == '}' && --depth == 0) {
                    return text.substring(start, index + 1)
                }
            }
        }
        return null
    }

    private fun field(
        text: String,
        key: String,
    ): String? {
        val match = Regex("\"$key\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").find(text) ?: return null
        return try {
            JSONObject("{\"value\":\"${match.groupValues[1]}\"}").getString("value")
        } catch (_: JSONException) {
            null
        }
    }

    private fun openGraph(
        html: String,
        recipe: InstagramRecipe,
    ): List<ResolvedMedia> {
        val attributes = Regex("([\\w:-]+)\\s*=\\s*([\"'])(.*?)\\2", RegexOption.DOT_MATCHES_ALL)
        val values = mutableMapOf<String, String>()
        Regex("<meta\\b[^>]*>", RegexOption.IGNORE_CASE).findAll(html).forEach { tag ->
            val attrs = attributes.findAll(tag.value).associate { it.groupValues[1].lowercase() to it.groupValues[3] }
            val key = attrs["property"] ?: attrs["name"]
            if (key != null && attrs["content"] != null) values[key.lowercase()] = attrs.getValue("content")
        }
        for (key in recipe.videoMeta) {
            values[key]?.let { media(it, ResolvedMedia.Kind.VIDEO) }?.let { return listOf(it) }
        }
        for (key in recipe.imageMeta) {
            values[key]?.let { media(it, ResolvedMedia.Kind.IMAGE) }?.let { return listOf(it) }
        }
        return emptyList()
    }

    private fun media(
        value: String,
        kind: ResolvedMedia.Kind,
    ): ResolvedMedia? {
        val decoded = value.replace("&amp;", "&").replace("&#38;", "&")
        if (decoded.length > MAX_MEDIA_URL_LENGTH) return null
        val url = decoded.replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "https://")
        val parsed = url.toHttpUrlOrNull() ?: return null
        if (!UrlNetworkPolicy.isSafeHttpsUrl(parsed)) return null
        return ResolvedMedia(url, kind)
    }

    private const val MAX_MEDIA_URL_LENGTH = 8192
    private const val POLARIS_KEY = "xig_polaris_media"
    private const val SJS_MARKER = "data-sjs"
    private const val MAX_SCRIPT_CHARS = 4 * 1024 * 1024
    private const val MAX_JSON_DEPTH = 64
    private const val MAX_CAROUSEL_ITEMS = 20
    private const val VIDEO_MEDIA_TYPE = 2

    private fun unescapeLayer(text: String): String =
        buildString {
            var index = 0
            while (index < text.length) {
                if (text[index] != '\\' || index + 1 >= text.length) {
                    append(text[index++])
                    continue
                }
                val next = text[index + 1]
                if (next == 'u' && index + 6 <= text.length) {
                    val code = text.substring(index + 2, index + 6).toIntOrNull(16)
                    if (code != null) {
                        append(code.toChar())
                        index += 6
                        continue
                    }
                }
                if (next == '\\' || next == '/' || next == '"') {
                    append(next)
                    index += 2
                } else {
                    append(text[index++])
                }
            }
        }
}
