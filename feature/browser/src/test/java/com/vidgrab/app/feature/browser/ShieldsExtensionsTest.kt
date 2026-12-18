package com.vidgrab.app.feature.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShieldsExtensionsTest {

    @Test
    fun `shields block known trackers but not first party or media`() {
        assertTrue(Shields.shouldBlock("https://www.google-analytics.com/analytics.js", "example.com"))
        assertTrue(Shields.shouldBlock("https://pagead2.googlesyndication.com/pagead/js/ads.js", "news.site"))
        assertFalse(Shields.shouldBlock("https://example.com/app.js", "example.com"))
        assertFalse(Shields.shouldBlock("https://cdn.example.com/video.mp4", "example.com"))
        assertFalse(Shields.shouldBlock("https://www.youtube.com/watch?v=1", "youtube.com"))
    }

    @Test
    fun `https upgrade skips local addresses`() {
        assertEquals("https://example.com/a", Shields.upgradeToHttps("http://example.com/a"))
        assertEquals("http://192.168.1.5/a", Shields.upgradeToHttps("http://192.168.1.5/a"))
        assertEquals("http://localhost:8080/a", Shields.upgradeToHttps("http://localhost:8080/a"))
        assertEquals("https://example.com/a", Shields.upgradeToHttps("https://example.com/a"))
    }

    @Test
    fun `match patterns follow webextension rules`() {
        assertTrue(Extensions.matchesPattern("*://*.example.com/*", "https://www.example.com/page"))
        assertTrue(Extensions.matchesPattern("*://*.example.com/*", "https://example.com/page"))
        assertFalse(Extensions.matchesPattern("*://*.example.com/*", "https://other.com/page"))
        assertTrue(Extensions.matchesPattern("https://example.com/watch*", "https://example.com/watch?v=1"))
        assertFalse(Extensions.matchesPattern("https://example.com/watch*", "http://example.com/watch"))
        assertTrue(Extensions.matchesPattern("<all_urls>", "https://anything.example/x"))
        assertTrue(Extensions.matchesPattern("*://*/*", "https://anything.example/x"))
    }

    @Test
    fun `chrome web store id is extracted`() {
        assertEquals(
            "cjpalhdlnbpafiamejdnhcphjbkeiagm",
            Extensions.chromeWebStoreId(
                "https://chromewebstore.google.com/detail/ublock-origin/cjpalhdlnbpafiamejdnhcphjbkeiagm",
            ),
        )
        assertNull(Extensions.chromeWebStoreId("https://example.com/extension.zip"))
    }

    @Test
    fun `crx header is stripped to the zip`() {
        val zip = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 1, 2, 3)
        // CRX3: magic, version=3, header length=4, 4 header bytes, then zip.
        val crx = "Cr24".toByteArray() + byteArrayOf(3, 0, 0, 0, 4, 0, 0, 0, 9, 9, 9, 9) + zip
        assertTrue(Extensions.stripCrxHeader(crx).contentEquals(zip))
        assertTrue(Extensions.stripCrxHeader(zip).contentEquals(zip))
    }

    @Test
    fun `crx download urls use current parameters and package magic is checked`() {
        val urls = Extensions.crxDownloadUrls("cjpalhdlnbpafiamejdnhcphjbkeiagm")
        assertTrue(urls.size >= 2)
        assertTrue(urls.all { it.contains("cjpalhdlnbpafiamejdnhcphjbkeiagm") && it.contains("acceptformat=crx2,crx3") })
        assertFalse(urls.first().contains("prodversion=120"))
        assertTrue(Extensions.isPackageBytes("Cr24xxxx".toByteArray()))
        assertTrue(Extensions.isPackageBytes(byteArrayOf(0x50,0x4B,3,4,0)))
        assertFalse(Extensions.isPackageBytes("<?xml version".toByteArray()))
        assertFalse(Extensions.isPackageBytes(ByteArray(0)))
    }

    @Test
    fun `userscript metadata is parsed`() {
        val meta = Extensions.parseUserscriptMeta(
            """
            // ==UserScript==
            // @name        Dark Example
            // @version     1.2
            // @match       *://*.example.com/*
            // @match       *://example.org/*
            // ==/UserScript==
            console.log(1);
            """.trimIndent(),
        )
        assertEquals(listOf("Dark Example"), meta["name"])
        assertEquals(2, meta["match"]?.size)
    }

    @Test
    fun `chrome web store gets desktop user agent`() {
        assertTrue(needsDesktopUserAgent("https://chromewebstore.google.com/"))
        assertTrue(needsDesktopUserAgent("https://chromewebstore.google.com/detail/ublock-origin/cjpalhdlnbpafiamejdnhcphjbkeiagm"))
        assertTrue(needsDesktopUserAgent("https://chrome.google.com/webstore/detail/x/abc"))
        assertFalse(needsDesktopUserAgent("https://www.google.com/"))
        assertFalse(needsDesktopUserAgent("https://example.com/chromewebstore.google.com"))
        assertEquals(DESKTOP_USER_AGENT, userAgentFor("https://chromewebstore.google.com/", false, "MobileUA"))
        assertEquals(DESKTOP_USER_AGENT, userAgentFor("https://example.com/", true, "MobileUA"))
        assertEquals("MobileUA", userAgentFor("https://example.com/", false, "MobileUA"))
    }
}
