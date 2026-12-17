package com.vidgrab.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.vidgrab.app.feature.home.OnboardingScreen
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** First-run intro flow: Next walks the 3 steps, Get started and Skip both finish. */
class OnboardingScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun nextThroughStepsThenGetStartedFinishes() {
        var finished = false
        compose.setContent { MaterialTheme { OnboardingScreen { finished = true } } }

        compose.onNodeWithTag("onboarding_root").assertIsDisplayed()
        compose.onNodeWithText("Paste or share a link").assertIsDisplayed()
        assertFalse(finished)

        compose.onNodeWithTag("onboarding_next").performClick()
        compose.onNodeWithText("Pick quality and download").assertIsDisplayed()

        compose.onNodeWithTag("onboarding_next").performClick()
        compose.onNodeWithText("Watch and listen your way").assertIsDisplayed()

        compose.onNodeWithTag("onboarding_get_started").performClick()
        assertTrue(finished)
    }

    @Test
    fun skipFinishesImmediately() {
        var finished = false
        compose.setContent { MaterialTheme { OnboardingScreen { finished = true } } }

        compose.onNodeWithTag("onboarding_skip").performClick()
        assertTrue(finished)
    }

    @Test
    fun backReturnsToPreviousStep() {
        compose.setContent { MaterialTheme { OnboardingScreen {} } }

        compose.onNodeWithTag("onboarding_next").performClick()
        compose.onNodeWithTag("onboarding_back").performClick()
        compose.onNodeWithText("Paste or share a link").assertIsDisplayed()
    }
}
