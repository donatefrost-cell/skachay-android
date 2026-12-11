package ru.skachay.app.recipes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RecipeFetcherTest {
    @Test
    fun acceptsValidatedDataAndRejectsInvalidOrOversizedResponses() {
        val good = File("../recipe-defaults/recipes.json").readText()
        val invalid = "{\"schema\":2}"
        val oversized = "x".repeat(65_537)

        assertEquals(Recipes(), RecipeFetcher { good }.fetch()?.recipes)
        assertNull(RecipeFetcher { invalid }.fetch())
        assertNull(RecipeFetcher { oversized }.fetch())
        assertNull(RecipeFetcher { null }.fetch())
    }

    @Test
    fun recipesComeFromAReleaseTagAndNeverFromTheMainBranch() {
        assertEquals(
            "https://raw.githubusercontent.com/donatefrost-cell/skachay-android/v0.3.20/recipe-defaults/recipes.json",
            RecipeFetcher.urlForRelease("v0.3.20"),
        )
        assertNull(RecipeFetcher.urlForRelease("main"))
        assertNull(RecipeFetcher.urlForRelease("v0.3.20/../../main"))
        assertFalse(
            RecipeFetcher.isAllowedEndpoint(
                "https://raw.githubusercontent.com/donatefrost-cell/skachay-android/main/recipe-defaults/recipes.json",
            ),
        )
    }

    @Test
    fun remoteEndpointIsPinnedToTheOfficialHttpsRecipeFile() {
        assertTrue(RecipeFetcher.isAllowedEndpoint(RAW_URL))
        assertFalse(RecipeFetcher.isAllowedEndpoint(RAW_URL.replace("https://", "http://")))
        assertFalse(
            RecipeFetcher.isAllowedEndpoint(
                RAW_URL.replace("raw.githubusercontent.com", "raw.githubusercontent.com.evil.example"),
            ),
        )
        assertFalse(
            RecipeFetcher.isAllowedEndpoint(
                "https://user@raw.githubusercontent.com/donatefrost-cell/skachay-android/v0.3.20/recipe-defaults/recipes.json",
            ),
        )
        assertFalse(RecipeFetcher.isAllowedEndpoint(RAW_URL + "?redirect=https://example.com"))
        assertFalse(RecipeFetcher.isAllowedEndpoint(RAW_URL.replace("recipe-defaults/recipes.json", "evil.json")))
    }

    private companion object {
        val RAW_URL = RecipeFetcher.urlForRelease("v0.3.20")!!
    }
}
