package ru.skachay.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import ru.skachay.app.settings.SettingsRepository
import ru.skachay.app.settings.UserMode

/** Turning the phone recreates the activity; the open screen must stay open instead of jumping back home. */
@RunWith(AndroidJUnit4::class)
class ScreenStateSurvivesRecreationTest {
    private val composeRule = createAndroidComposeRule<MainActivity>()

    // Onboarding must be finished before the activity starts, otherwise the welcome screen is shown.
    @get:Rule
    val rules: TestRule =
        RuleChain
            .outerRule(
                object : TestRule {
                    override fun apply(
                        base: Statement,
                        description: Description,
                    ): Statement =
                        object : Statement() {
                            override fun evaluate() {
                                val context = InstrumentationRegistry.getInstrumentation().targetContext
                                runBlocking { SettingsRepository.forContext(context).selectMode(UserMode.SIMPLE) }
                                base.evaluate()
                            }
                        }
                },
            ).around(composeRule)

    @Test
    fun settingsStayOpenAfterRecreation() {
        composeRule.onNodeWithContentDescription("Настройки").performClick()
        composeRule.onNodeWithText("Режим").assertIsDisplayed()

        composeRule.activityRule.scenario.recreate()

        composeRule.onNodeWithText("Режим").assertIsDisplayed()
    }

    @Test
    fun typedLinkSurvivesRecreation() {
        // Not a YouTube link, so no network preview appears next to the field.
        val link = "https://example.com/clip.mp4"
        val field = composeRule.onNodeWithText("Ссылка на видео или фото")
        field.performTextClearance()
        field.performTextInput(link)

        composeRule.activityRule.scenario.recreate()

        // An update banner from GitHub may push the field below the fold on a small screen.
        composeRule.onNodeWithText(link).performScrollTo().assertIsDisplayed()
    }
}
