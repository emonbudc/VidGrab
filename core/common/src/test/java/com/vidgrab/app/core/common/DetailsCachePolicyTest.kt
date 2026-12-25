package com.vidgrab.app.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DetailsCachePolicyTest {

    private val now = 1_800_000_000_000L // fixed epoch ms
    private fun signed(expireEpochSec: Long) =
        "https://rr1---sn.example.googlevideo.com/videoplayback?expire=$expireEpochSec&itag=22"

    @Test
    fun `earliest expiry wins across urls`() {
        val urls = listOf(signed(now / 1000 + 7200), null, signed(now / 1000 + 3600), "https://example.com/v.mp4")
        assertEquals(now + 3600_000, DetailsCachePolicy.earliestExpiryMs(urls))
        assertNull(DetailsCachePolicy.earliestExpiryMs(listOf("https://example.com/v.mp4", null)))
    }

    @Test
    fun `signed entry served until expiry margin`() {
        val urls = listOf(signed(now / 1000 + 3600))
        assertTrue(DetailsCachePolicy.isFresh(now - 60_000, urls, now))
        // Inside the 2-minute safety margin: re-extract instead of risking a 403.
        val nearExpiry = listOf(signed(now / 1000 + 60))
        assertFalse(DetailsCachePolicy.isFresh(now - 60_000, nearExpiry, now))
        val expired = listOf(signed(now / 1000 - 10))
        assertFalse(DetailsCachePolicy.isFresh(now - 60_000, expired, now))
    }

    @Test
    fun `unsigned entry uses short ttl and hard cap applies`() {
        val urls = listOf("https://example.com/v.mp4")
        assertTrue(DetailsCachePolicy.isFresh(now - 10 * 60_000, urls, now))
        assertFalse(DetailsCachePolicy.isFresh(now - 31 * 60_000, urls, now))
        // Even a long-lived signed URL is capped at the max age.
        val longLived = listOf(signed(now / 1000 + 24 * 3600))
        assertFalse(DetailsCachePolicy.isFresh(now - DetailsCachePolicy.DISK_MAX_AGE_MS, longLived, now))
    }
}
