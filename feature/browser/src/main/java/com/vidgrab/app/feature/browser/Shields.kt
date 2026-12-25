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
        // Suffix lookup instead of scanning every entry: h is down when h or
        // any parent domain of h is in the set (same rule as before).
        val down = _settings.value.downForHosts
        if (down.isEmpty()) return false
        var suffix = h
        while (true) {
            if (suffix in down) return true
            val dot = suffix.indexOf('.')
            if (dot < 0) return false
            suffix = suffix.substring(dot + 1)
        }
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
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return shouldBlock(host, uri.path.orEmpty().lowercase(), uri.rawQuery.orEmpty().lowercase(), pageHost)
    }

    /**
     * [shouldBlock] with the request already split by the caller.
     * shouldInterceptRequest runs for every subresource (every media segment
     * included) and already holds an android.net.Uri, so it must not pay for
     * a second URI parse here. [host], [path] and [query] are lower-case.
     */
    fun shouldBlock(host: String, path: String, query: String, pageHost: String?): Boolean {
        val s = _settings.value
        if (!s.enabled || !s.blockAdsTrackers || isDownFor(pageHost)) return false
        // Media (the thing VidGrab exists to download) is never blocked, even
        // when an ad network happens to host the file.
        if (isMediaPath(path)) return false
        if (isTrackerHost(host)) return true
        val page = pageHost?.lowercase()?.removePrefix("www.")
        val firstParty = page != null && (host == page || host.endsWith(".$page") || page.endsWith(".$host"))
        // Unmistakable ad endpoints are blocked even first-party: many sites
        // proxy/alias ad scripts through their own domain, which is why ads
        // were still showing everywhere with the old first-party exemption.
        if (STRONG_AD_PATH_MARKERS.any { path.contains(it) }) return true
        if (AD_QUERY_MARKERS.any { query.contains(it) }) return true
        // A site's own /ads/ folder is only blocked when the file itself is
        // ad-named; plain /ad/ or /ads/ paths also hold legitimate site JS.
        if (path.contains("/ads/") && AD_FILENAME.containsMatchIn(path.substringAfterLast('/'))) return true
        if (firstParty) return false
        if (isAdHostLabel(host)) return true
        if (path.contains("/ads/")) return true
        // Generic markers (/track, /collect, /pixel…) must never stop code or
        // data a page runs on: third-party CDNs serve real JS/CSS/JSON/WASM
        // from such paths, and blocking them broke whole sites (v1.3.0).
        // Specific ad scripts above and known tracker hosts still block.
        if (isCodeOrDataPath(path)) return false
        return AD_PATH_MARKERS.any { path.contains(it) }
    }

    /** Subdomain labels that exist only to serve ads/tracking (ads., adserver., …). */
    private fun isAdHostLabel(host: String): Boolean {
        val labels = host.split('.')
        if (labels.size < 3) return false
        return labels.dropLast(2).any { it in AD_HOST_LABELS }
    }

    fun isTrackerHost(host: String): Boolean {
        // Host-indexed lookup: a host is a tracker when it or any parent
        // domain is listed. Walking the host's own suffixes (a handful of
        // set lookups) replaces scanning the whole list with endsWith on
        // every request — identical result, far less work per segment.
        var suffix = host.lowercase()
        while (true) {
            if (suffix in TRACKER_HOSTS) return true
            val dot = suffix.indexOf('.')
            if (dot < 0) return false
            suffix = suffix.substring(dot + 1)
        }
    }

    private fun isCodeOrDataPath(path: String): Boolean =
        path.substringAfterLast('.', "") in CODE_OR_DATA_EXTENSIONS

    /**
     * Media is never blocked (see [shouldBlock]). Segments and manifests
     * (.ts/.m4s/.mpd, googlevideo's /videoplayback) count as media too:
     * they are the bulk of requests during playback, and stopping one
     * stalls the player instead of removing an ad box.
     */
    fun isMediaPath(path: String): Boolean =
        path.substringAfterLast('.', "") in MEDIA_EXTENSIONS ||
            path.endsWith("/videoplayback")

    private val CODE_OR_DATA_EXTENSIONS = setOf("js", "mjs", "css", "json", "wasm", "map")

    private val MEDIA_EXTENSIONS = setOf(
        "mp4", "m4v", "webm", "mov", "flv", "ogv",
        "m3u8", "m3u", "mpd", "ts", "m4s",
        "mp3", "m4a", "aac", "ogg", "wav", "flac",
        "jpg", "jpeg", "png", "webp", "gif",
    )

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

    /** Cached [cosmeticScript] for the down-host set it was built from. */
    @Volatile private var cosmeticCache: Pair<Set<String>, String>? = null

    /** Cosmetic script honouring per-site Shields-down hosts. */
    fun cosmeticScript(): String {
        // Rebuilding this concatenates the whole selector script; it only
        // changes when the down-host set does, so cache it.
        val downHosts = _settings.value.downForHosts
        cosmeticCache?.let { if (it.first == downHosts) return it.second }
        val down = downHosts.joinToString(",") { "'$it'" }
        val script = "if(![$down].some(function(h){var x=location.hostname.replace(/^www\\./,'');return x===h||x.endsWith('.'+h);})){\n" + COSMETIC_JS + "\n}"
        cosmeticCache = downHosts to script
        return script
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
 // getImageData is left alone: mutating readback breaks canvas apps,
 // editors and captchas. Only toDataURL on a copy is farbled.
 function maskGL(proto){if(!proto)return; var orig=proto.getParameter;
   proto.getParameter=function(p){
     if(p===37445)return 'VidGrab';            // UNMASKED_VENDOR_WEBGL
     if(p===37446)return 'VidGrab Shield';     // UNMASKED_RENDERER_WEBGL
     return orig.apply(this,arguments);};}
 if(window.WebGLRenderingContext)maskGL(WebGLRenderingContext.prototype);
 if(window.WebGL2RenderingContext)maskGL(WebGL2RenderingContext.prototype);
}catch(e){}})();
"""

    // Blocked even when served from the site's own domain.
    private val STRONG_AD_PATH_MARKERS = listOf(
        "/pagead/", "/adsense/", "/adserver/", "/adservice/", "/doubleclick",
        "/adsbygoogle", "/google_ads", "/gpt.js", "/pubads", "/prebid",
        "/adx/", "/vast/", "/vpaid",
        "/bannerad", "/popunder", "/popads", "/propeller", "/monetag",
        "/exoclick",
        // Not here on purpose: generic /ad/ and /ads/ (legit site JS lives
        // there), /advertisement (article slugs), and analytics/tag-manager
        // JS (gtm/gtag/analytics/fbevents/hotjar/clarity) — first-party
        // copies are often load-bearing for consent and site features, and
        // the third-party originals are blocked by host below.
    )

    // Ad-named files only ("ad.js", "banner-ad.js"); never "load.js"/"shadow.js".
    private val AD_FILENAME = Regex("""(^|[-_.])ads?([-_.]|$)|banner|sponsor|promo|popunder|popads""")

    private val AD_PATH_MARKERS = listOf(
        "/collect", "/beacon", "/pixel", "/tr?", "/track", "/tracking",
        "/analytics", "/metrics", "/telemetry", "/sponsor", "/promo/",
        "/affiliate", "/clickthrough", "/impression",
    )

    private val AD_QUERY_MARKERS = listOf(
        "google_ads", "ad_type=", "adformat=", "adsbygoogle", "doubleclick",
    )

    private val AD_HOST_LABELS = setOf(
        "ads", "adserver", "adservice", "adsystem", "adnxs", "pagead",
        "syndication", "doubleclick", "analytics", "tracker", "tracking",
        "telemetry", "popunder", "popads", "propellerads", "monetag",
        // Not labels: ad, banner, metrics, pixel, beacon, sponsored — too
        // often legitimate site/CDN subdomains serving real JS.
    )

    /**
     * Cosmetic filtering: network blocking alone leaves the ad boxes (and
     * first-party/inline ads) on screen, so known ad containers are hidden
     * and collapsed. A MutationObserver keeps catching ads injected later.
     * Selectors are specific ad containers only — never video/player elements.
     */
    const val COSMETIC_JS = """
(function(){try{
 if(window.__vgCosmetic)return; window.__vgCosmetic=true;
 var css=[
  'ins.adsbygoogle','ins[data-ad-client]','[data-ad-slot]','[data-ad-client]',
  '[id^="google_ads"]','[id^="div-gpt-ad"]','[id*="gpt-ad"]','.gpt-ad',
  'iframe[src*="doubleclick"]','iframe[src*="googlesyndication"]',
  'iframe[src*="googleadservices"]','iframe[src*="amazon-adsystem"]',
  'iframe[src*="taboola"]','iframe[src*="outbrain"]','iframe[src*="mgid"]',
  'iframe[src*="exoclick"]','iframe[src*="propeller"]','iframe[src*="adsterra"]',
  '.ad-slot','.ad-container','.ad-wrapper','.ad-banner','.ad-box','.ad-unit',
  '.ad-placeholder','.advertisement','.advertisements',
  '.banner-ad','.sticky-ad','.ad-sticky','.floating-ad','.popup-ad',
  '[class*="taboola"]','[id^="taboola-"]','.OUTBRAIN','[class*="outbrain"]',
  '[class*="mgid"]','[id*="mgid"]','[class*="revcontent"]',
  '[aria-label="Advertisement"]','[aria-label="advertisement"]'
 ].join(',')+'{display:none!important;visibility:hidden!important;height:0!important;min-height:0!important;margin:0!important;padding:0!important;}';
 function apply(){
   try{
     if(!document.getElementById('vg-cosmetic')){
       var st=document.createElement('style'); st.id='vg-cosmetic'; st.textContent=css;
       (document.head||document.documentElement).appendChild(st);
     }
   }catch(e){}
 }
 apply();
 try{
   var mo=new MutationObserver(function(){apply();});
   mo.observe(document.documentElement,{childList:true,subtree:true});
   setTimeout(function(){try{mo.disconnect();}catch(e){}},120000);
 }catch(e){}
 document.addEventListener('DOMContentLoaded',apply);
}catch(e){}})();
"""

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
        "chartbeat.com", "parsely.com",
        "amazon-adsystem.com", "assoc-amazon.com",
        "criteo.com", "criteo.net", "taboola.com", "outbrain.com",
        "mgid.com", "revcontent.com", "adnxs.com", "adsrvr.org",
        "rubiconproject.com", "pubmatic.com", "openx.net", "casalemedia.com",
        "smartadserver.com", "adform.net", "yieldmo.com", "sharethrough.com",
        "indexww.com", "3lift.com", "bidswitch.net", "contextweb.com",
        "zedo.com", "adtech.de", "advertising.com", "moatads.com",
        "doubleverify.com", "iasds01.com", "adsafeprotected.com",
        
        "mc.yandex.ru", "metrika.yandex.ru",
        "hm.baidu.com", "cnzz.com",
        
        
        "singular.net", "tenjin.io", "appmetrica.yandex.ru",
        "adcolony.com", "applovin.com", "unityads.unity3d.com",
        "inmobi.com", "mopub.com", "chartboost.com", "vungle.com",
        "tapjoy.com", "ironsrc.com", "supersonicads.com",
        "popads.net", "propellerads.com", "adsterra.com", "exoclick.com",
        "juicyads.com", "trafficjunky.net", "ero-advertising.com",
        "hilltopads.com", "clickadu.com", "adcash.com", "yllix.com",
        "monetag.com", "popcash.net", "popmyads.com", "ad-maven.com",
        "admaven.com", "galaksion.com", "evadav.com", "pushnami.com",
        
        "adroll.com", "adition.com", "adblade.com", "adgebra.com",
        "adform.com", "adskeeper.com", "adspyglass.com", "adsupply.com",
        "adtelligent.com", "advidi.com", "affinity.com", "audiencex.com",
        "bidvertiser.com", "buysellads.com", "carbonads.com", "chitika.com",
        "clicksor.com", "coinzilla.com", "content.ad", "cpalead.com",
        "dianomi.com", "disqusads.com", "districtm.com", "dotomi.com",
        "dyntrk.com", "easy-ads.com", "ezoic.com", "ezoic.net",
        "flashtalking.com", "gumgum.com", "infolinks.com", "innity.com",
        "intellitxt.com", "kargo.com", "kontera.com", "lijit.com",
        "liveintent.com", "lotame.com", "medianet.com", "media.net",
        "mediavine.com", "nextmillennium.com", "nitropay.com", "nativo.com",
        "onetag.com", "openx.com", "playwire.com", "plista.com",
        "rtbhouse.com", "sovrn.com",
        "spotxchange.com", "spotx.tv", "teads.tv", "teads.com",
        "tremorhub.com", "triplelift.com", "valueclick.com", "verizonmedia.com",
        "vidazoo.com", "widespace.com", "xandr.com", "zemanta.com",
        "zergnet.com", "smaato.net", "smaato.com", "fyber.com",
        "digitalthrottle.com", "lkqd.net", "springserve.com",
        "googleads.g.doubleclick.net", "tpc.googlesyndication.com",
        "adtrafficquality.google",
        "ads.google.com", "www.googleadservices.com",
        "an.facebook.com", "pixel.facebook.com",
        "events.redditmedia.com", "alb.reddit.com", "ads.reddit.com",
        "analytics.pinterest.com", "ct.pinterest.com",
        
        "ads.yahoo.com", "analytics.yahoo.com", "gemini.yahoo.com",
        "ads.nexage.com", "ads.pubmatic.com", "ads.rubiconproject.com",
        "ads.contextweb.com", "ads.criteo.com", "gum.criteo.com",
        "static.criteo.net", "bidder.criteo.com",
        "cdn.taboola.com", "trc.taboola.com", "nr.taboola.com",
        "widgets.outbrain.com", "log.outbrain.com", "amplify.outbrain.com",
        "jsc.mgid.com", "servicer.mgid.com", "api.mgid.com",
        "s.exoclick.com", "syndication.exoclick.com", "main.exoclick.com",
        "a.realsrv.com", "realsrv.com", "tsyndicate.com",
        "go.oclasrv.com", "oclasrv.com", "go.mnaspm.com",
        "kiosked.com", "strossle.com", "ligatus.com", "smartclip.net",
        "freewheel.tv", "fwmrm.net", "innovid.com", "cedexis.com",
        "moat.com", "z.moatads.com", "px.moatads.com",
        "securepubads.g.doubleclick.net", "partner.googleadservices.com",
    )
}
