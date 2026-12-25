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
    fun `shields block first party ad endpoints and ad subdomains but keep media`() {
        assertTrue(Shields.shouldBlock("https://news.site/ads/banner.js", "news.site"))
        assertTrue(Shields.shouldBlock("https://news.site/pagead/show_ads.js", "news.site"))
        assertTrue(Shields.shouldBlock("https://ads.news-cdn.com/x.js", "news.site"))
        assertTrue(Shields.shouldBlock("https://cdn.monetag.com/tag.js", "news.site"))
        assertFalse(Shields.shouldBlock("https://news.site/video.mp4", "news.site"))
        assertFalse(Shields.shouldBlock("https://ads.example.com/movie.m3u8", "news.site"))
        assertFalse(Shields.shouldBlock("https://news.site/article/advertising-history", "news.site"))
        assertTrue(Shields.COSMETIC_JS.contains("adsbygoogle"))
        assertTrue(Shields.cosmeticScript().contains("location.hostname"))
    }

    @Test
    fun `shields do not block site js css or functional hosts`() {
        // v1.3.0 overblocking: generic markers and functional hosts broke sites.
        assertFalse(Shields.shouldBlock("https://news.site/ad/app.js", "news.site"))
        assertFalse(Shields.shouldBlock("https://news.site/ads/load.js", "news.site"))
        assertFalse(Shields.shouldBlock("https://news.site/gtm.js", "news.site"))
        assertFalse(Shields.shouldBlock("https://cdn.third-party.com/track/player.js", "news.site"))
        assertFalse(Shields.shouldBlock("https://cdn.third-party.com/collect/config.json", "news.site"))
        assertFalse(Shields.shouldBlock("https://browser.sentry.io/bundle.js", "news.site"))
        assertFalse(Shields.shouldBlock("https://widget.intercom.io/widget.js", "news.site"))
        assertFalse(Shields.shouldBlock("https://api.map.baidu.com/api.js", "news.site"))
        assertFalse(Shields.shouldBlock("https://news.site/advertisement-history", "news.site"))
        // Ads still blocked.
        assertTrue(Shields.shouldBlock("https://news.site/ads/banner.js", "news.site"))
        assertTrue(Shields.shouldBlock("https://cdn.third-party.com/ads/anything.js", "news.site"))
        assertTrue(Shields.shouldBlock("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "news.site"))
        assertTrue(Shields.shouldBlock("https://www.googletagmanager.com/gtm.js", "news.site"))
        assertTrue(Shields.shouldBlock("https://cdn.third-party.com/pixel/collect", "news.site"))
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
    fun `dnr url filters and rules match like chrome`() {
        assertTrue(DnrRule.urlFilterMatches("||ads.example.com^", "https://ads.example.com/banner.js"))
        assertTrue(DnrRule.urlFilterMatches("||example.com/ads/*", "https://www.example.com/ads/x.js"))
        assertFalse(DnrRule.urlFilterMatches("||ads.example.com^", "https://example.com/page"))
        assertTrue(DnrRule.urlFilterMatches("|https://tracker.test/pixel*", "https://tracker.test/pixel?id=1"))
        val rules = ExtensionRuntime.parseDnrRules(
            "[{\"id\":1,\"priority\":2,\"action\":{\"type\":\"block\"}," +
                "\"condition\":{\"urlFilter\":\"||doubleclick.net^\"}}," +
                "{\"id\":2,\"priority\":1,\"action\":{\"type\":\"allow\"}," +
                "\"condition\":{\"requestDomains\":[\"example.com\"]}}]",
        )
        assertEquals(2, rules.size)
        assertTrue(rules[0].matches("https://ad.doubleclick.net/x", "news.site"))
        assertFalse(rules[0].matches("https://cdn.example.com/x", "news.site"))
        assertTrue(rules[1].matches("https://cdn.example.com/x", "news.site"))
    }

    @Test
    fun `media segments and manifests are never blocked`() {
        // Playback segments are the bulk of browser requests; Shields'
        // media exemption covers them so the fast path can skip its scans.
        assertFalse(Shields.shouldBlock("https://cdn.example.com/v/seg-12.ts", "news.site"))
        assertFalse(Shields.shouldBlock("https://cdn.example.com/v/chunk.m4s", "news.site"))
        assertFalse(Shields.shouldBlock("https://cdn.example.com/v/manifest.mpd", "news.site"))
        assertFalse(Shields.shouldBlock("https://rr2---sn.example.googlevideo.com/videoplayback?id=1", "youtube.com"))
        assertTrue(Shields.isMediaPath("/v/seg-12.ts"))
        assertFalse(Shields.isMediaPath("/ads/banner.js"))
        // Tracker hosts still block non-media, subdomains included.
        assertTrue(Shields.isTrackerHost("a.b.doubleclick.net"))
        assertFalse(Shields.isTrackerHost("notdoubleclick.net"))
        assertFalse(Shields.isTrackerHost("doubleclick.net.evil.com"))
    }

    @Test
    fun `dnr rules index only when provably host scoped`() {
        assertEquals(
            listOf("doubleclick.net"),
            DnrRule(urlFilter = "||doubleclick.net^").indexHosts(),
        )
        assertEquals(
            listOf("example.com"),
            DnrRule(urlFilter = "||example.com/ads/*").indexHosts(),
        )
        assertEquals(
            listOf("example.com"),
            DnrRule(requestDomains = listOf("example.com"), regexFilter = "ads").indexHosts(),
        )
        // Anything that could match another host stays unindexed.
        assertNull(DnrRule(urlFilter = "||doubleclick.net").indexHosts())
        assertNull(DnrRule(urlFilter = "/ads/*").indexHosts())
        assertNull(DnrRule(regexFilter = "doubleclick").indexHosts())
        assertNull(DnrRule().indexHosts())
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
