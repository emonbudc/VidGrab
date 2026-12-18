package com.vidgrab.app.feature.browser

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Brave-style Shields for the in-app browser.
 *
 * Engine note: Brave ships as a full Chromium fork and publishes no embeddable
 * core/library for other Android apps, so VidGrab cannot literally bundle
 * "Brave core". The browser runs on Android's Chromium WebView (the same Blink/V8
 * engine Brave is built on) and Shields implements the Brave protections that can
 * be enforced from the host app: ad/tracker request blocking, HTTPS upgrading,
 * third-party cookie control and fingerprint farbling.
 */
data class ShieldsSettings(
    /** Master switch. On by default (owner decision). */
    val enabled: Boolean = true,
    val blockAdsTrackers: Boolean = true,
    val httpsUpgrade: Boolean = true,
    val fingerprintProtection: Boolean = true,
    /** Brave default: cross-site cookies are blocked. */
    val blockThirdPartyCookies: Boolean = true,
    /** Hosts where the user lowered Shields ("Shields down for this site"). */
    val downForHosts: Set<String> = emptySet(),
    /** Lifetime blocked-request count, shown on the start page. */
    val totalBlocked: Long = 0,
)

object Shields {
    private const val PREFS = "vidgrab_shields"
    private val _settings = MutableStateFlow(ShieldsSettings())
    val settings: StateFlow<ShieldsSettings> = _settings
    private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        _settings.value = ShieldsSettings(
            enabled = p.getBoolean("enabled", true),
            blockAdsTrackers = p.getBoolean("ads", true),
            httpsUpgrade = p.getBoolean("https", true),
            fingerprintProtection = p.getBoolean("fingerprint", true),
            blockThirdPartyCookies = p.getBoolean("cookies3p", true),
            downForHosts = p.getStringSet("down", emptySet()).orEmpty().toSet(),
            totalBlocked = p.getLong("totalBlocked", 0),
        )
    }

    private fun save() {
        val s = _settings.value
        prefs?.edit()
            ?.putBoolean("enabled", s.enabled)
            ?.putBoolean("ads", s.blockAdsTrackers)
            ?.putBoolean("https", s.httpsUpgrade)
            ?.putBoolean("fingerprint", s.fingerprintProtection)
            ?.putBoolean("cookies3p", s.blockThirdPartyCookies)
            ?.putStringSet("down", s.downForHosts)
            ?.putLong("totalBlocked", s.totalBlocked)
            ?.apply()
    }

    fun update(transform: (ShieldsSettings) -> ShieldsSettings) {
        _settings.update(transform)
        save()
    }

    fun setDownForHost(host: String?, down: Boolean) {
        val h = host?.lowercase()?.removePrefix("www.") ?: return
        update { s -> s.copy(downForHosts = if (down) s.downForHosts + h else s.downForHosts - h) }
    }

    fun isDownFor(host: String?): Boolean {
        val h = host?.lowercase()?.removePrefix("www.") ?: return false
        return _settings.value.downForHosts.any { h == it || h.endsWith(".$it") }
    }

    fun countBlocked(n: Int = 1) {
        _settings.update { it.copy(totalBlocked = it.totalBlocked + n) }
        // Persist lazily and rarely: this runs on the network thread for every
        // blocked request, and a prefs write per tracker is needless churn.
        if (_settings.value.totalBlocked % 25L == 0L) {
            prefs?.edit()?.putLong("totalBlocked", _settings.value.totalBlocked)?.apply()
        }
    }

    /**
     * True when [url] is an ad/tracker request that Shields should stop.
     * First-party requests are never blocked (a site may serve its own media),
     * except for the well-known ad/tracker endpoints that are never content.
     */
    fun shouldBlock(url: String, pageHost: String?): Boolean {
        val s = _settings.value
        if (!s.enabled || !s.blockAdsTrackers || isDownFor(pageHost)) return false
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        if (host == pageHost?.lowercase()) return false
        if (isTrackerHost(host)) return true
        val path = (uri.path.orEmpty()).lowercase()
        // Cross-site requests to unmistakable ad/tracking paths.
        return AD_PATH_MARKERS.any { path.contains(it) } && !isMediaPath(path)
    }

    fun isTrackerHost(host: String): Boolean {
        val h = host.lowercase()
        return TRACKER_HOSTS.any { h == it || h.endsWith(".$it") }
    }

    private fun isMediaPath(path: String): Boolean =
        listOf(".mp4", ".m4v", ".webm", ".m3u8", ".mp3", ".m4a", ".jpg", ".jpeg", ".png", ".webp", ".gif")
            .any { path.endsWith(it) }

    /** http:// -> https:// for navigations, except local/LAN addresses that have no certificate. */
    fun upgradeToHttps(url: String): String {
        val s = _settings.value
        if (!s.enabled || !s.httpsUpgrade) return url
        if (!url.startsWith("http://", ignoreCase = true)) return url
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: return url
        if (isDownFor(host)) return url
        if (host == "localhost" || host.endsWith(".local") || isPrivateIp(host)) return url
        return "https://" + url.substring(7)
    }

    private fun isPrivateIp(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        return nums[0] == 10 || nums[0] == 127 ||
            (nums[0] == 172 && nums[1] in 16..31) ||
            (nums[0] == 192 && nums[1] == 168)
    }

    /**
     * Fingerprint farbling, Brave-style: canvas readback gets tiny per-session
     * noise so the same device does not produce a stable fingerprint, and the
     * WebGL vendor/renderer strings are generalised. Drawing itself is untouched.
     */
    const val FINGERPRINT_JS = """
(function(){try{
 if(window.__vgFarble)return; window.__vgFarble=true;
 var seed=Math.floor(Math.random()*255);
 function noise(data){for(var i=0;i<data.length;i+=997){data[i]=(data[i]+seed)%256;}return data;}
 var origToDataURL=HTMLCanvasElement.prototype.toDataURL;
 HTMLCanvasElement.prototype.toDataURL=function(){try{
   var ctx=this.getContext('2d');
   if(ctx&&this.width>0&&this.height>0&&this.width<4096&&this.height<4096){
     // Farble a copy: the page's own canvas must never be mutated.
     var copy=document.createElement('canvas'); copy.width=this.width; copy.height=this.height;
     var cctx=copy.getContext('2d'); cctx.drawImage(this,0,0);
     var img=cctx.getImageData(0,0,copy.width,copy.height); noise(img.data); cctx.putImageData(img,0,0);
     return origToDataURL.apply(copy,arguments);
   }}catch(e){}
   return origToDataURL.apply(this,arguments);};
 var origGetImageData=CanvasRenderingContext2D.prototype.getImageData;
 CanvasRenderingContext2D.prototype.getImageData=function(){
   var img=origGetImageData.apply(this,arguments);
   try{noise(img.data);}catch(e){}
   return img;};
 function maskGL(proto){if(!proto)return; var orig=proto.getParameter;
   proto.getParameter=function(p){
     if(p===37445)return 'VidGrab';            // UNMASKED_VENDOR_WEBGL
     if(p===37446)return 'VidGrab Shield';     // UNMASKED_RENDERER_WEBGL
     return orig.apply(this,arguments);};}
 if(window.WebGLRenderingContext)maskGL(WebGLRenderingContext.prototype);
 if(window.WebGL2RenderingContext)maskGL(WebGL2RenderingContext.prototype);
 try{Object.defineProperty(navigator,'hardwareConcurrency',{get:function(){return 4;}});}catch(e){}
 try{Object.defineProperty(navigator,'deviceMemory',{get:function(){return 4;}});}catch(e){}
}catch(e){}})();
"""

    private val AD_PATH_MARKERS = listOf(
        "/pagead/", "/adsense/", "/adserver/", "/adservice/", "/doubleclick",
        "/gtag/js", "/gtm.js", "/analytics.js", "/collect?", "/beacon",
        "/pixel", "/tr?", "/fbevents", "/hotjar", "/clarity.js",
    )

    /**
     * Well-known ad/tracker hosts (a compact built-in list in the spirit of
     * Brave's default Shields list; not a copy of Brave's list).
     */
    private val TRACKER_HOSTS = setOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "google-analytics.com", "googletagmanager.com", "googletagservices.com",
        "adservice.google.com", "pagead2.googlesyndication.com",
        "connect.facebook.net",
        "analytics.twitter.com", "ads-twitter.com", "static.ads-twitter.com",
        "ads.linkedin.com", "snap.licdn.com", "px.ads.linkedin.com",
        "analytics.tiktok.com", "ads.tiktok.com",
        "bat.bing.com", "ads.microsoft.com", "clarity.ms",
        "hotjar.com", "static.hotjar.com", "script.hotjar.com",
        "mixpanel.com", "api.mixpanel.com", "cdn.mxpnl.com",
        "segment.io", "cdn.segment.com", "api.segment.io",
        "amplitude.com", "api.amplitude.com", "cdn.amplitude.com",
        "fullstory.com", "edge.fullstory.com",
        "mouseflow.com", "luckyorange.com", "crazyegg.com",
        "scorecardresearch.com", "quantserve.com", "quantcount.com",
        "comscore.com", "chartbeat.com", "parsely.com",
        "amazon-adsystem.com", "assoc-amazon.com",
        "criteo.com", "criteo.net", "taboola.com", "outbrain.com",
        "mgid.com", "revcontent.com", "adnxs.com", "adsrvr.org",
        "rubiconproject.com", "pubmatic.com", "openx.net", "casalemedia.com",
        "smartadserver.com", "adform.net", "yieldmo.com", "sharethrough.com",
        "indexww.com", "3lift.com", "bidswitch.net", "contextweb.com",
        "zedo.com", "adtech.de", "advertising.com", "moatads.com",
        "doubleverify.com", "iasds01.com", "adsafeprotected.com",
        "newrelic.com", "nr-data.net", "sentry.io", "bugsnag.com",
        "onesignal.com", "pushwoosh.com", "intercom.io", "widget.intercom.io",
        "crisp.chat", "tawk.to", "zdassets.com", "zopim.com",
        "yandex.ru", "mc.yandex.ru", "metrika.yandex.ru",
        "baidu.com", "hm.baidu.com", "cnzz.com",
        "vimeo.com", "f.vimeocdn.com", // player analytics beacons are on player.vimeo.com; keep host exact-match safe below
        "scorecardresearch.com", "imrworldwide.com", "nielsen.com",
        "kochava.com", "adjust.com", "appsflyer.com", "branch.io",
        "singular.net", "tenjin.io", "appmetrica.yandex.ru",
        "adcolony.com", "applovin.com", "unityads.unity3d.com",
        "inmobi.com", "mopub.com", "chartboost.com", "vungle.com",
        "tapjoy.com", "ironsrc.com", "supersonicads.com",
        "popads.net", "propellerads.com", "adsterra.com", "exoclick.com",
        "juicyads.com", "trafficjunky.net", "ero-advertising.com",
        "hilltopads.com", "clickadu.com", "adcash.com", "yllix.com",
    ).minus("vimeo.com") // never block a video host itself
}
