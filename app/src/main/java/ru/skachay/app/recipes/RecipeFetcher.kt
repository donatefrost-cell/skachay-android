package ru.skachay.app.recipes

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import ru.skachay.app.network.UrlNetworkPolicy
import ru.skachay.app.network.readUtf8Bounded
import ru.skachay.app.updates.ReleaseFetcher
import ru.skachay.app.updates.ReleaseParser
import java.io.IOException

internal data class RecipeDocument(
    val json: String,
    val recipes: Recipes,
)

internal fun interface RecipeSource {
    fun read(): String?
}

internal class RecipeFetcher(
    private val source: RecipeSource = GithubRecipeSource(),
) {
    fun fetch(): RecipeDocument? {
        val json =
            try {
                source.read() ?: return null
            } catch (_: IOException) {
                return null
            }
        val recipes = RecipeCodec.parse(json) ?: return null
        return RecipeDocument(json, recipes)
    }

    companion object {
        internal const val MAX_BYTES = 65_536
        private const val ALLOWED_HOST = "raw.githubusercontent.com"

        /**
         * Recipes come from the latest published release, not from the `main` branch:
         * a push alone no longer changes how every installed app downloads; only a release does.
         */
        private val ALLOWED_PATH =
            Regex("""^/donatefrost-cell/skachay-android/v\d{1,4}\.\d{1,3}(?:\.\d{1,3})?/recipe-defaults/recipes\.json$""")

        /** The recipe file as it was in release [tag], or null for anything that is not a release tag. */
        fun urlForRelease(tag: String): String? =
            if (ReleaseParser.versionCode(tag) == null) {
                null
            } else {
                "https://raw.githubusercontent.com/donatefrost-cell/skachay-android/$tag/recipe-defaults/recipes.json"
            }

        internal fun isAllowedEndpoint(value: String): Boolean {
            val endpoint = value.toHttpUrlOrNull() ?: return false
            return isAllowedEndpoint(endpoint)
        }

        private fun isAllowedEndpoint(endpoint: HttpUrl): Boolean =
            endpoint.host == ALLOWED_HOST &&
                ALLOWED_PATH.matches(endpoint.encodedPath) &&
                endpoint.query == null &&
                endpoint.fragment == null &&
                endpoint.username.isEmpty() &&
                endpoint.password.isEmpty() &&
                UrlNetworkPolicy.isSafeHttpsUrl(endpoint)
    }
}

private class GithubRecipeSource : RecipeSource {
    private val client =
        UrlNetworkPolicy.publicHttpsClient(
            callTimeoutSeconds = 30,
            allowedRedirectHostSuffixes = setOf("api.github.com", "raw.githubusercontent.com"),
        )

    override fun read(): String? {
        val tag = latestReleaseTag() ?: return null
        val url = RecipeFetcher.urlForRelease(tag)?.takeIf(RecipeFetcher::isAllowedEndpoint) ?: return null
        return get(url, RecipeFetcher.MAX_BYTES)
    }

    private fun latestReleaseTag(): String? {
        if (!ReleaseFetcher.isAllowedEndpoint(ReleaseFetcher.API_URL)) return null
        val json = get(ReleaseFetcher.API_URL, ReleaseFetcher.MAX_JSON_BYTES, "application/vnd.github+json") ?: return null
        return try {
            JSONObject(json).optString("tag_name").takeIf { it.isNotEmpty() }
        } catch (_: JSONException) {
            null
        }
    }

    private fun get(
        url: String,
        maxBytes: Int,
        accept: String? = null,
    ): String? {
        val request =
            Request
                .Builder()
                .url(url)
                .header("User-Agent", "Skachay/0.1 Android")
                .apply { accept?.let { header("Accept", it) } }
                .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            response.body.readUtf8Bounded(maxBytes)
        }
    }
}
