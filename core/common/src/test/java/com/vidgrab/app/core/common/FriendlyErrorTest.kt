package com.vidgrab.app.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class FriendlyErrorTest {
    @Test
    fun mapsKnownErrorsToPlainEnglish() {
        assertEquals("No internet connection. Check your connection and try again.",
            FriendlyError.message(RuntimeException("Unable to resolve host \"youtube.com\"")))
        assertEquals("This video is private or needs sign-in, so it can't be opened here.",
            FriendlyError.message(RuntimeException("Private video. Sign in to confirm")))
        assertEquals("Your storage is full. Free up some space and try again.",
            FriendlyError.message(RuntimeException("write failed: ENOSPC (No space left on device)")))
    }

    @Test
    fun unknownErrorsUseFallbackWithoutRawDetail() {
        val msg = FriendlyError.message(RuntimeException("java.lang.IllegalStateException: secret/path"), "Search failed. Please try again.")
        assertEquals("Search failed. Please try again.", msg)
        assertFalse(msg.contains("secret"))
    }
}
