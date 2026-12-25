package com.vidgrab.app.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingAndGesturesTest {
    @Test
    fun freshInstallGetsIntro() {
        assertFalse(onboardingSeenFor(hasExistingData = false, stored = null))
    }

    @Test
    fun existingUserCountsAsSeen() {
        assertTrue(onboardingSeenFor(hasExistingData = true, stored = null))
    }

    @Test
    fun storedFlagWins() {
        assertTrue(onboardingSeenFor(hasExistingData = false, stored = true))
        assertFalse(onboardingSeenFor(hasExistingData = true, stored = false))
    }

    @Test
    fun defaultSettingsDoNotTriggerIntroBeforeLoad() {
        assertTrue(AppSettings().onboardingSeen)
    }

    @Test
    fun prefetchDefaultsToWifiOnly() {
        assertEquals(PrefetchMode.WIFI_ONLY, AppSettings().prefetchMode)
        // Mobile-data head prefetch is opt-in: never spend mobile data unasked.
        assertFalse(AppSettings().mobileHeadPrefetch)
    }

    @Test
    fun masterSwitchTurnsEveryGestureOff() {
        val off = AppSettings(playerGestures = false)
        assertFalse(off.brightnessGestureOn)
        assertFalse(off.volumeGestureOn)
        assertFalse(off.seekGestureOn)
        assertFalse(off.holdSpeedGestureOn)
        assertFalse(off.doubleTapGestureOn)
    }

    @Test
    fun individualSwitchesApplyWhileMasterIsOn() {
        val s = AppSettings(gestureVolume = false, gestureSeek = false)
        assertTrue(s.brightnessGestureOn)
        assertFalse(s.volumeGestureOn)
        assertFalse(s.seekGestureOn)
        assertTrue(s.holdSpeedGestureOn)
        assertTrue(s.doubleTapGestureOn)
    }
}
