package com.vidgrab.app.feature.browser

import com.vidgrab.app.core.designsystem.QtIconButton
import com.vidgrab.app.core.designsystem.icon.QtIcons
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import com.vidgrab.app.core.common.Format
import com.vidgrab.app.core.common.LoginSites
import com.vidgrab.app.core.designsystem.PillButton
import androidx.compose.foundation.background
import com.vidgrab.app.core.designsystem.pressable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.zIndex
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vidgrab.app.core.common.Urls
import com.vidgrab.app.core.model.HistoryEntry
import com.vidgrab.app.core.model.Site
import com.vidgrab.app.core.playerui.findActivity
import com.vidgrab.app.core.playerui.PipState
import com.vidgrab.app.core.ui.brandFor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel

private val YT_WATCH = Regex("""youtube\.com/(watch\?|shorts/)|youtu\.be/""")

/** Desktop Chrome identity for sites that refuse mobile browsers outright. */
internal const val DESKTOP_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

/**
 * The Chrome Web Store serves a "desktop only" wall to mobile user agents, so
 * store pages always load with a desktop UA (the in-app install bar still
 * handles the actual extension install).
 */
internal fun needsDesktopUserAgent(url: String): Boolean {
    val host = Urls.host(url) ?: return false
    return host == "chromewebstore.google.com" ||
        (host == "chrome.google.com" && url.contains("/webstore"))
}

internal fun userAgentFor(url: String, desktopMode: Boolean, defaultUserAgent: String?): String =
    if (desktopMode || needsDesktopUserAgent(url)) DESKTOP_USER_AGENT else defaultUserAgent ?: DESKTOP_USER_AGENT

/**
 * Reports every <video> on the page (playing state, size, duration, sources) plus the page title/image.
 * Also hooks play events so a video is reported the moment it starts.
 */
private const val SNIFF_JS = """
(function(){try{
 if(!window.__qtHooked){window.__qtHooked=true; window.__qtId=Math.random().toString(36).slice(2); window.__qtTouch=0;
  ['touchstart','pointerdown','click','keydown'].forEach(function(e){document.addEventListener(e,function(ev){window.__qtTouch=Date.now();
   // A tap on a video (or its controls overlay) means the user picked that video.
   var t=ev.touches&&ev.touches[0]?ev.touches[0]:ev; if(t.clientX==null||!window.__qtSeen)return;
   window.__qtSeen.forEach(function(v){var r=v.getBoundingClientRect();
    if(t.clientX>=r.left&&t.clientX<=r.right&&t.clientY>=r.top&&t.clientY<=r.bottom)v.__qtUser=true;});},true);});
  window.__qtSeen=new Set();
  function mark(v){try{window.__qtSeen.add(v);var ua=navigator.userActivation;
   if((ua&&ua.isActive)||Date.now()-window.__qtTouch<5000)v.__qtUser=true;}catch(x){}}
  document.addEventListener('play',function(e){mark(e.target);},true);
  // Players inside shadow DOM don't send events to the document; catch them when they call play().
  try{var op=HTMLMediaElement.prototype.play;HTMLMediaElement.prototype.play=function(){mark(this);setTimeout(function(){window.__qtScan&&window.__qtScan();},300);return op.apply(this,arguments);};}catch(x){}
  ['play','playing','loadedmetadata'].forEach(function(e){document.addEventListener(e,function(){setTimeout(function(){window.__qtScan&&window.__qtScan();},250);},true);});
  setInterval(function(){window.__qtScan&&window.__qtScan();},2000);}
 window.__qtScan=function(){try{
  var vw=window.innerWidth||document.documentElement.clientWidth||0, vids=[], all=new Set();
  function walk(root){root.querySelectorAll('video').forEach(function(v){all.add(v);});
   root.querySelectorAll('*').forEach(function(el){if(el.shadowRoot)walk(el.shadowRoot);});}
  walk(document);
  if(window.__qtSeen)window.__qtSeen.forEach(function(v){if(v.isConnected&&v.tagName==='VIDEO')all.add(v);});
  all.forEach(function(v){ if(window.__qtSeen)window.__qtSeen.add(v);
   var r=v.getBoundingClientRect(), s=[];
   if(v.currentSrc)s.push(v.currentSrc); if(v.src)s.push(v.src);
   v.querySelectorAll('source').forEach(function(x){if(x.src)s.push(x.src);});
   vids.push({s:s,u:!!v.__qtUser,p:!v.paused&&!v.ended,t:v.currentTime||0,d:isFinite(v.duration)?v.duration:-1,m:!!v.muted,l:!!v.loop,w:r.width||0,vw:vw,po:v.poster||''});
  });
  function meta(p){var m=document.querySelector('meta[property="'+p+'"],meta[name="'+p+'"]');return m?m.content:null;}
  if(!vids.length&&window!==window.top)return;
  QtSniffer.report(JSON.stringify({f:window.__qtId,top:window===window.top,v:vids,t:meta('og:title')||document.title,i:meta('og:image')}));
 }catch(e){}};
 window.__qtScan();
}catch(e){}})();
"""

/**
 * For the invisible browser behind the share sheet: every video plays at volume 0 (nothing is heard) and counts
 * as started by the user, so the page's main video is detected exactly as when the user taps play.
 */
private const val SILENT_JS = """
(function(){try{
 if(window.__qtSilent)return; window.__qtSilent=true;
 function hush(v){try{v.__qtUser=true; if(v.volume!==0)v.volume=0;}catch(x){}}
 ['play','playing','volumechange','loadedmetadata'].forEach(function(e){document.addEventListener(e,function(ev){
  if(ev.target&&ev.target.tagName&&/^(VIDEO|AUDIO)$/.test(ev.target.tagName))hush(ev.target);},true);});
 try{var op=HTMLMediaElement.prototype.play;HTMLMediaElement.prototype.play=function(){hush(this);return op.apply(this,arguments);};}catch(x){}
 document.querySelectorAll('video,audio').forEach(hush);
 // Nobody can tap play on an invisible page, so start the player like the user would (silently). Many players
 // (e.g. Vimeo's) only load the video once play is pressed.
 function kick(){try{
  var vs=document.querySelectorAll('video'), playing=false;
  vs.forEach(function(v){if(!v.paused&&!v.ended)playing=true;});
  if(playing)return;
  vs.forEach(function(v){hush(v);var p=v.play();if(p&&p.catch)p.catch(function(){});});
  var b=document.querySelector('[aria-label="Play"],[aria-label^="Play video"],[data-play-button],.vp-big-play-button,.vjs-big-play-button,.ytp-large-play-button,.jw-display-icon-display,.plyr__control--overlaid');
  if(b)b.click();
 }catch(x){}}
 setTimeout(kick,800); setInterval(kick,2500);
}catch(e){}})();
"""

/**
 * Only the parts of the rendered page the page parser reads: title, meta
 * (og:/twitter:/video:), <source>/<video> tags, JSON-LD, player-config
 * data attributes, and inline scripts that mention a stream or a known
 * player key. Serialising the whole DOM (outerHTML) on a heavy page
 * costs main-thread time and a multi-MB string bridge crossing, three
 * times per page (finished + delayed + history update), for markup the
 * parser never looks at. Very large scripts are windowed around the
 * markers instead of shipped whole (mediaDefinitions arrays stay whole:
 * the parser needs the balanced array). Falls back to outerHTML if
 * anything in here throws.
 */
private const val GRAB_JS = """
(function(){try{
 var out=[];
 if(document.title)out.push('<title>'+document.title.replace(/</g,'&lt;')+'</title>');
 document.querySelectorAll('meta,source').forEach(function(el){out.push(el.outerHTML);});
 document.querySelectorAll('video').forEach(function(v){try{
   var c=v.cloneNode(false);
   if(!c.getAttribute('src')&&v.currentSrc)c.setAttribute('src',v.currentSrc);
   out.push(c.outerHTML);}catch(e){}});
 document.querySelectorAll('[data-setup],[data-config],[data-player],[data-video],[data-src],[data-file]')
  .forEach(function(el){out.push(el.outerHTML);});
 var marker=/mediaDefinitions|setVideoUrl|setVideoHLS|browser_native|playable_url|playAddr|video_url|video_duration|hlsUrl|hls_url|manifestUrl|\.mp4|\.m3u8|\.webm|\.mov/;
 document.querySelectorAll('script').forEach(function(s){
  var t=s.textContent; if(!t)return;
  if((s.type||'').indexOf('ld+json')>=0){out.push('<script type="application/ld+json">'+t+'</script>');return;}
  if(!marker.test(t))return;
  if(t.length<=262144||t.indexOf('mediaDefinitions')>=0){out.push(t);return;}
  var re=new RegExp(marker.source,'g'),m,n=0;
  while((m=re.exec(t))!==null&&n<24){
   out.push(t.substring(Math.max(0,m.index-1500),m.index+1500));
   re.lastIndex=m.index+1500; n++;
  }
 });
 return out.join('\n');
}catch(e){try{return document.documentElement.outerHTML;}catch(x){return '';}}})();
"""

/** Last fragment handed to each view model, to skip identical re-parses. */
private val lastGrab = java.util.Collections.synchronizedMap(
    java.util.WeakHashMap<BrowserViewModel, Triple<String, Pair<Int, Int>, Long>>(),
)

/** Hands the rendered page (after scripts, with the user's session) to the page parser. */
private fun grabHtml(view: WebView, vm: BrowserViewModel) {
    val url = view.url ?: return
    view.evaluateJavascript(GRAB_JS) { quoted ->
        val html = runCatching { org.json.JSONArray("[$quoted]").getString(0) }.getOrNull() ?: return@evaluateJavascript
        // The delayed re-grabs exist for players that inject config late;
        // when the fragment is unchanged the parse result would be too.
        // The short window keeps a later back-navigation re-parsing.
        val now = System.currentTimeMillis()
        val fingerprint = html.hashCode() to html.length
        synchronized(lastGrab) {
            val prev = lastGrab[vm]
            if (prev != null && prev.first == url && prev.second == fingerprint && now - prev.third < 4000) {
                return@evaluateJavascript
            }
            lastGrab[vm] = Triple(url, fingerprint, now)
        }
        vm.onPageHtml(url, html)
    }
}

/** Media file extensions worth sniffing as download candidates (not segments). */
private val SNIFF_EXTENSIONS = setOf("mp4", "m4v", "m4a", "mp3", "webm", "mov", "flv", "m3u8")

/**
 * Runs fetch() inside the page so requests carry the page's own cookies, origin and TLS session —
 * used for quality lists and playlists that refuse requests from outside the browser.
 */
private class PageFetcher {
    private val pending = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<String?>>()
    var webView: WebView? = null

    @JavascriptInterface
    fun fetchResult(id: String, text: String?) {
        pending.remove(id)?.complete(text)
    }

    suspend fun fetch(url: String): String? {
        val view = webView ?: return null
        val id = java.util.UUID.randomUUID().toString()
        val d = kotlinx.coroutines.CompletableDeferred<String?>()
        pending[id] = d
        val js = "fetch(" + org.json.JSONObject.quote(url) + ",{credentials:'include'}).then(function(r){return r.ok?r.text():null})" +
            ".then(function(t){QtFetch.fetchResult('" + id + "',t)}).catch(function(){QtFetch.fetchResult('" + id + "',null)});"
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { view.evaluateJavascript(js, null) }
        return kotlinx.coroutines.withTimeoutOrNull(15_000) { d.await() }.also { pending.remove(id) }
    }
}

/** The app's own new-tab page, drawn by [BrowserHome] instead of a web page. */
const val BROWSER_HOME = "vidgrab://home"

/**
 * Page host shared with shouldInterceptRequest, which Android calls on a
 * network (binder) thread. WebView methods such as getUrl() may only be
 * called on the UI thread — calling them there crashed the app on page load
 * (v1.2.0). The UI thread keeps this holder current instead.
 */
private class PageHostHolder {
    @Volatile var host: String? = null

    /**
     * Which scripts were registered at document start for the current
     * WebView. Those already ran for every frame of the navigation, so
     * page-finished must not inject them a second time; scripts that
     * were off at creation (Shields toggled since) still inject there.
     * UI thread only.
     */
    var sniffAtStart = false
    var fingerprintAtStart = false
    var cosmeticAtStart = false
    var silentAtStart = false

    /** Last URL extension content scripts were injected for (UI thread). */
    var lastExtensionUrl: String? = null

    /** Media URLs already reported to the view model this page load. */
    val seenMedia: MutableSet<String> =
        java.util.Collections.synchronizedSet(LinkedHashSet())
}

/**
 * Inject extension content scripts for [url], once per URL per page load.
 * The script itself is guarded per href, but building/sending it on every
 * SPA history update still cost disk reads and a renderer parse; a reload
 * or navigation resets this via onPageStarted.
 */
private fun injectExtensions(view: WebView, url: String, holder: PageHostHolder) {
    if (holder.lastExtensionUrl == url) return
    holder.lastExtensionUrl = url
    runCatching { Extensions.injectionScript(url) }.getOrNull()?.let { view.evaluateJavascript(it, null) }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(
    startUrl: String,
    autoDownload: Boolean = false,
    onClose: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenBookmarks: () -> Unit,
    onOpenSites: () -> Unit = {},
    onOpenAccounts: () -> Unit = {},
    onLogin: (siteId: String, switchAccount: Boolean) -> Unit = { _, _ -> },
    /** Invisible and muted (behind the share sheet): no sound, no history. */
    silent: Boolean = false,
    /** Separates browser states that open the same URL (each share gets a fresh one). */
    stateKey: String = startUrl,
    /** Shown as a bottom-bar destination: no Close button and the page stops above the floating bar. */
    isTab: Boolean = false,
) {
    val vm = koinViewModel<BrowserViewModel>(key = stateKey)
    val fetcher = remember { PageFetcher() }
    LaunchedEffect(Unit) { vm.autoDownload = autoDownload; vm.pageFetch = fetcher::fetch; vm.recordHistory = !silent }
    val ui by vm.ui.collectAsStateWithLifecycle()
    val saved by vm.bookmarked.collectAsStateWithLifecycle()
    val sites by vm.sites.collectAsStateWithLifecycle()
    val history by vm.history.collectAsStateWithLifecycle()
    val loginStates by SiteSessions.states.collectAsStateWithLifecycle()
    val currentSite = remember(ui.url) { LoginSites.forUrl(ui.url) }
    LaunchedEffect(currentSite) { currentSite?.let(SiteSessions::refresh) }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) { SiteSessions.refresh() }
    val context = LocalContext.current
    val koinPlayer = koinInject<com.vidgrab.app.core.media.PlayerController>()
    val keyboard = LocalSoftwareKeyboardController.current
    var webView by remember { mutableStateOf<WebView?>(null) }
    val startsAtHome = startUrl.isBlank() || startUrl == BROWSER_HOME
    var home by remember { mutableStateOf(startsAtHome && ui.url.isBlank()) }
    var editing by remember { mutableStateOf(false) }
    var address by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var shieldsSheet by remember { mutableStateOf(false) }
    var extensionsSheet by remember { mutableStateOf(false) }
    var desktopMode by remember { mutableStateOf(false) }
    var defaultUserAgent by remember { mutableStateOf<String?>(null) }
    var storeInstallBusy by remember { mutableStateOf(false) }
    var storeInstallMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    // Init before the WebView factory runs so saved Shields/extension state applies to the first page.
    remember { Shields.init(context); Extensions.init(context); ExtensionRuntime.init(context); true }
    val shields by Shields.settings.collectAsStateWithLifecycle()
    val installedExtensions by Extensions.list.collectAsStateWithLifecycle()
    // Phase 2: keep background workers in step with install/enable/remove.
    LaunchedEffect(installedExtensions) {
        if (!silent) ExtensionRuntime.syncWorkers(context)
    }
    var customView by remember { mutableStateOf<View?>(null) }
    val pageHost = remember { PageHostHolder() }
    var webViewGeneration by remember { mutableStateOf(0) }
    var rendererCrashes by remember { mutableStateOf(0) }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(editing) {
        if (editing) {
            delay(80)
            runCatching { focusRequester.requestFocus() }
        }
    }

    /** Switches the WebView UA for [url]; returns true when it actually changed. */
    fun applyUserAgent(view: WebView?, url: String): Boolean {
        if (view == null) return false
        val desired = userAgentFor(url, desktopMode, defaultUserAgent)
        if (view.settings.userAgentString == desired) return false
        view.settings.userAgentString = desired
        vm.userAgent = desired
        return true
    }

    fun navigateTo(raw: String) {
        val t = raw.trim()
        if (t.isEmpty()) return
        editing = false
        keyboard?.hide()
        home = false
        webView?.onResume()
        val target = Shields.upgradeToHttps(if (Urls.looksLikeUrl(t)) Urls.normalize(t) else Urls.googleSearch(t))
        pageHost.host = Urls.host(target)
        applyUserAgent(webView, target)
        webView?.loadUrl(target)
    }

    fun goHome() {
        editing = false
        menu = false
        keyboard?.hide()
        home = true
        webView?.evaluateJavascript("document.querySelectorAll('video,audio').forEach(function(v){try{v.pause()}catch(e){}})", null)
        webView?.stopLoading()
        webView?.clearHistory()
        webView?.onPause()
        vm.onHome()
    }

    val isNative = YT_WATCH.containsMatchIn(ui.url)
    // Only when the user is on a video and it is playing — never on listing/home pages.
    // Instagram posts offer their photos too, so the button shows before (or without) any video playing.
    val canDownload = !home && (isNative || ui.mainVideo != null || ui.pageMedia != null ||
        com.vidgrab.app.core.extractor.InstagramReader.shortcode(ui.url) != null)
    val fallbackUrl = startUrl.takeUnless { it.isBlank() || it == BROWSER_HOME }.orEmpty()
    val shownUrl = if (home) "" else ui.url.ifBlank { fallbackUrl }.removePrefix("https://").removePrefix("http://")
    val secure = (ui.url.ifBlank { fallbackUrl }).startsWith("https")

    BackHandler {
        when {
            customView != null -> webView?.webChromeClient?.onHideCustomView()
            editing -> { editing = false; keyboard?.hide() }
            home -> onClose()
            webView?.canGoBack() == true -> webView?.goBack()
            else -> onClose()
        }
    }

    // Periodically re-scan the page for players that load lazily. When the
    // sniffer was registered at document start it is already in every
    // frame (with its own interval), so a tiny scan trigger replaces
    // re-sending and re-parsing the whole script every 2.5 s; the silent
    // script's guard made its re-injection a no-op anyway.
    LaunchedEffect(webView, ui.url, home) {
        while (!home) {
            delay(2500)
            val view = webView ?: continue
            if (silent && !pageHost.silentAtStart) view.evaluateJavascript(SILENT_JS, null)
            if (pageHost.sniffAtStart) {
                view.evaluateJavascript("window.__qtScan&&window.__qtScan();", null)
            } else {
                view.evaluateJavascript(SNIFF_JS, null)
            }
        }
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Row(Modifier.fillMaxWidth().zIndex(1f).background(MaterialTheme.colorScheme.surface).padding(horizontal = 4.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!isTab) QtIconButton(QtIcons.Close, "Close", onClose)
                if (isTab && !home) {
                    QtIconButton(
                        QtIcons.ArrowBack, "Back", { webView?.goBack() },
                        enabled = ui.canGoBack, size = 40.dp, iconSize = 20.dp,
                    )
                    QtIconButton(
                        QtIcons.ArrowBack, "Forward", { webView?.goForward() },
                        modifier = Modifier.rotate(180f), enabled = ui.canGoForward, size = 40.dp, iconSize = 20.dp,
                    )
                } else if (!isTab && ui.canGoBack) {
                    QtIconButton(QtIcons.ArrowBack, "Back", { webView?.goBack() }, size = 44.dp, iconSize = 20.dp)
                }
                if (editing) {
                    TextField(
                        address, { address = it }, Modifier.weight(1f).focusRequester(focusRequester), singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge,
                        placeholder = { Text("Search or type URL") },
                        shape = RoundedCornerShape(24.dp),
                        colors = TextFieldDefaults.colors(
                            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                            disabledIndicatorColor = Color.Transparent,
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            focusedTextColor = MaterialTheme.colorScheme.onSurface,
                            unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
                            disabledTextColor = MaterialTheme.colorScheme.onSurface,
                            cursorColor = MaterialTheme.colorScheme.primary,
                            focusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unfocusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = {
                            if (address.isBlank()) { editing = false; keyboard?.hide() } else navigateTo(address)
                        }),
                    )
                } else {
                    Row(
                        Modifier.weight(1f).padding(horizontal = 4.dp, vertical = 6.dp).clip(RoundedCornerShape(24.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .pressable(scaleDown = 0.99f, onClick = {
                                address = if (home) "" else ui.url.ifBlank { fallbackUrl }
                                editing = true
                            })
                            .padding(start = 12.dp, end = 2.dp, top = 7.dp, bottom = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            when {
                                home -> QtIcons.Search
                                secure -> QtIcons.Lock
                                else -> QtIcons.Public
                            },
                            null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            if (home) "Search or type URL" else shownUrl,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (home) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f).padding(start = 10.dp),
                        )
                        if (!home) {
                            // Brave-style Shields button in the (top) address bar, with blocked count.
                            val shieldsActive = shields.enabled && !Shields.isDownFor(Urls.host(ui.url))
                            Box {
                                QtIconButton(
                                    QtIcons.Shield,
                                    "Shields ${if (shieldsActive) "up" else "down"}, ${ui.blockedOnPage} blocked",
                                    { shieldsSheet = true },
                                    size = 44.dp, iconSize = 19.dp,
                                    tint = if (shieldsActive) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (shieldsActive && ui.blockedOnPage > 0) {
                                    Text(
                                        if (ui.blockedOnPage > 99) "99+" else "${ui.blockedOnPage}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                        modifier = Modifier.align(Alignment.TopEnd)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(MaterialTheme.colorScheme.primary)
                                            .padding(horizontal = 4.dp, vertical = 1.dp),
                                    )
                                }
                            }
                            QtIconButton(QtIcons.Refresh, "Reload", { webView?.reload() }, size = 44.dp, iconSize = 18.dp)
                        }
                    }
                }
                if (isTab && !home) QtIconButton(QtIcons.Home, "Home", { goHome() }, size = 44.dp, iconSize = 20.dp)
                Box {
                    QtIconButton(QtIcons.MoreVert, "More", { menu = true })
                    DropdownMenu(menu, { menu = false }) {
                        if (!home) {
                            DropdownMenuItem(text = { Text(if (saved) "Saved" else "Save page") }, leadingIcon = {
                                Icon(if (saved) QtIcons.Bookmark else QtIcons.BookmarkBorder, null)
                            }, onClick = { vm.toggleBookmark(); menu = false })
                            DropdownMenuItem(text = { Text("Home") }, leadingIcon = { Icon(QtIcons.Home, null) },
                                onClick = { menu = false; goHome() })
                        } else {
                            DropdownMenuItem(text = { Text("Add shortcut") }, leadingIcon = { Icon(QtIcons.Add, null) },
                                onClick = { menu = false; onOpenSites() })
                        }
                        currentSite?.takeUnless { home }?.let { site ->
                            val signedIn = loginStates[site.id] == true
                            DropdownMenuItem(
                                text = { Text(if (signedIn) "Switch ${site.name} account" else "Sign in to ${site.name}") },
                                leadingIcon = { Icon(loginIcon(site), null) },
                                onClick = { menu = false; onLogin(site.id, signedIn) },
                            )
                        }
                        DropdownMenuItem(text = { Text("Shields") }, leadingIcon = { Icon(QtIcons.Shield, null) },
                            onClick = { menu = false; shieldsSheet = true })
                        DropdownMenuItem(text = { Text("Extensions") }, leadingIcon = { Icon(QtIcons.Tune, null) },
                            onClick = { menu = false; extensionsSheet = true })
                        DropdownMenuItem(text = { Text("Chrome Web Store") }, leadingIcon = { Icon(QtIcons.Public, null) },
                            onClick = { menu = false; navigateTo("https://chromewebstore.google.com/") })
                        DropdownMenuItem(
                            text = { Text(if (desktopMode) "Desktop mode: On" else "Desktop mode: Off") },
                            leadingIcon = { Icon(if (desktopMode) QtIcons.CheckBox else QtIcons.CheckBoxBlank, null) },
                            onClick = {
                                desktopMode = !desktopMode
                                menu = false
                                if (!home && ui.url.isNotBlank()) {
                                    applyUserAgent(webView, ui.url)
                                    webView?.reload()
                                }
                            },
                        )
                        DropdownMenuItem(text = { Text("Accounts") }, leadingIcon = { Icon(QtIcons.Person, null) },
                            onClick = { menu = false; onOpenAccounts() })
                        DropdownMenuItem(text = { Text("Saved pages") }, leadingIcon = { Icon(QtIcons.Collections, null) },
                            onClick = { menu = false; onOpenBookmarks() })
                        DropdownMenuItem(text = { Text("History") }, leadingIcon = { Icon(QtIcons.History, null) },
                            onClick = { menu = false; onOpenHistory() })
                        if (!home) {
                            DropdownMenuItem(text = { Text("Copy link") }, leadingIcon = { Icon(QtIcons.ContentCopy, null) }, onClick = {
                                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("url", ui.url))
                                menu = false
                            })
                            DropdownMenuItem(text = { Text("Share") }, leadingIcon = { Icon(QtIcons.Share, null) }, onClick = {
                                context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, ui.url), "Share"))
                                menu = false
                            })
                            DropdownMenuItem(text = { Text("Open in browser") }, leadingIcon = { Icon(QtIcons.OpenInNew, null) }, onClick = {
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ui.url))) }
                                menu = false
                            })
                        }
                    }
                }
            }
            if (!home && ui.progress in 1..99) LinearProgressIndicator(progress = { ui.progress / 100f }, modifier = Modifier.fillMaxWidth())
            // On a Chrome Web Store listing, offer one-tap install of that extension.
            if (!home && Extensions.chromeWebStoreId(ui.url) != null) {
                Row(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        storeInstallMessage ?: "Install this extension in VidGrab?",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    PillButton(
                        if (storeInstallBusy) "Installing…" else "Install",
                        {
                            if (!storeInstallBusy) {
                                storeInstallBusy = true; storeInstallMessage = null
                                val pageUrl = ui.url
                                scope.launch {
                                    val result = Extensions.installFromUrl(pageUrl)
                                    storeInstallBusy = false
                                    storeInstallMessage = result.fold(
                                        onSuccess = { "Installed ${it.name}." },
                                        onFailure = { it.message ?: "Install failed" },
                                    )
                                }
                            }
                        },
                        icon = QtIcons.Download, enabled = !storeInstallBusy,
                    )
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
              key(webViewGeneration) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            setBackgroundColor(android.graphics.Color.WHITE)
                            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.mediaPlaybackRequiresUserGesture = false
                            // Explicitly the platform default: honour HTTP cache
                            // headers. LOAD_CACHE_ELSE_NETWORK would serve stale
                            // pages and expired player configs for a faster paint.
                            settings.cacheMode = WebSettings.LOAD_DEFAULT
                            // Keep the renderer important while visible (video
                            // playback); waive it when hidden so background tabs
                            // can be reclaimed — except the invisible share-sheet
                            // page, which must keep running unseen.
                            if (Build.VERSION.SDK_INT >= 26) {
                                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, !silent)
                            }
                            settings.loadWithOverviewMode = true
                            settings.useWideViewPort = true
                            settings.builtInZoomControls = true
                            settings.displayZoomControls = false
                            // Pages are remote web content: nothing local should be reachable, and https pages must
                            // not pull plain-http subresources.
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.setGeolocationEnabled(false)
                            // Ad scripts open pop-ups/pop-unders on any tap; only real links the user tapped may open.
                            settings.javaScriptCanOpenWindowsAutomatically = false
                            settings.setSupportMultipleWindows(true)
                            // Sign-ins (Facebook, Instagram…) live in the WebView's own cookie store; VidGrab never sees passwords.
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(
                                this, !(Shields.settings.value.enabled && Shields.settings.value.blockThirdPartyCookies),
                            )
                            // Run the detector in every frame (embedded players live in iframes) from the very start.
                            pageHost.sniffAtStart = false
                            pageHost.fingerprintAtStart = false
                            pageHost.cosmeticAtStart = false
                            pageHost.silentAtStart = false
                            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                                WebViewCompat.addDocumentStartJavaScript(this, SNIFF_JS, setOf("*"))
                                pageHost.sniffAtStart = true
                                if (Shields.settings.value.enabled && Shields.settings.value.fingerprintProtection) {
                                    WebViewCompat.addDocumentStartJavaScript(this, Shields.FINGERPRINT_JS, setOf("*"))
                                    pageHost.fingerprintAtStart = true
                                }
                                if (!silent && Shields.settings.value.enabled && Shields.settings.value.blockAdsTrackers) {
                                    WebViewCompat.addDocumentStartJavaScript(this, Shields.cosmeticScript(), setOf("*"))
                                    pageHost.cosmeticAtStart = true
                                }
                                if (silent) {
                                    WebViewCompat.addDocumentStartJavaScript(this, SILENT_JS, setOf("*"))
                                    pageHost.silentAtStart = true
                                }
                            }
                            if (defaultUserAgent == null) defaultUserAgent = settings.userAgentString
                            vm.userAgent = settings.userAgentString
                            addJavascriptInterface(object {
                                @JavascriptInterface
                                fun report(json: String) {
                                    val o = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return
                                    val arr = o.optJSONArray("v") ?: org.json.JSONArray()
                                    val videos = (0 until arr.length()).map { i ->
                                        val v = arr.getJSONObject(i)
                                        val srcs = v.optJSONArray("s")
                                        PageVideo(
                                            sources = (0 until (srcs?.length() ?: 0)).map { srcs!!.getString(it) }.distinct(),
                                            userStarted = v.optBoolean("u"),
                                            playing = v.optBoolean("p"), currentTime = v.optDouble("t", 0.0), duration = v.optDouble("d", -1.0),
                                            muted = v.optBoolean("m"), loop = v.optBoolean("l"), width = v.optDouble("w", 0.0),
                                            viewportWidth = v.optDouble("vw", 0.0), poster = v.optString("po").ifBlank { null },
                                        )
                                    }
                                    val title = o.optString("t").ifBlank { null }
                                    val image = if (o.isNull("i")) null else o.optString("i").ifBlank { null }
                                    val frame = o.optString("f")
                                    val top = o.optBoolean("top", true)
                                    post { vm.onPageReport(frame, top, videos, if (top) title else null, if (top) image else null) }
                                }
                            }, "QtSniffer")
                            addJavascriptInterface(fetcher, "QtFetch")
                            // Extension runtime bridge: storage, messaging, DNR, alarms.
                            ExtensionRuntime.attachPage(this)
                            addJavascriptInterface(ExtensionRuntime.Bridge(fromBackground = false), "VidGrabExt")
                            fetcher.webView = this
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                    val u = request.url.toString()
                                    if (u.startsWith("http")) {
                                        val upgraded = Shields.upgradeToHttps(u)
                                        if (request.isForMainFrame) {
                                            // Desktop-only sites (Chrome Web Store) must get the desktop UA on the
                                            // very first request, so reload manually when the UA has to change.
                                            val uaChanged = applyUserAgent(view, upgraded)
                                            if (upgraded != u || uaChanged) {
                                                view.loadUrl(upgraded)
                                                return true
                                            }
                                        }
                                        return false
                                    }
                                    // The invisible page behind the share sheet must never open another app (e.g. Facebook's
                                    // "open in app" bounce); it stays on the web page.
                                    if (silent) {
                                        runCatching { Intent.parseUri(u, Intent.URI_INTENT_SCHEME).getStringExtra("browser_fallback_url") }
                                            .getOrNull()?.takeIf { it.startsWith("http") }?.let(view::loadUrl)
                                        return true
                                    }
                                    val intent = runCatching {
                                        if (u.startsWith("intent:")) Intent.parseUri(u, Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, Uri.parse(u))
                                    }.getOrNull() ?: return true
                                    // Sites try to bounce visitors into their app; stay in the browser unless the user tapped a link.
                                    val fallback = intent.getStringExtra("browser_fallback_url")
                                    if (!request.hasGesture()) {
                                        if (fallback != null) view.loadUrl(fallback)
                                        return true
                                    }
                                    runCatching { view.context.startActivity(intent) }.onFailure { if (fallback != null) view.loadUrl(fallback) }
                                    return true
                                }

                                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                                    pageHost.host = Urls.host(url)
                                    pageHost.lastExtensionUrl = null
                                    pageHost.seenMedia.clear()
                                    vm.onPageStarted(url)
                                    vm.onNavState(view.canGoBack(), view.canGoForward())
                                }

                                override fun onPageFinished(view: WebView, url: String) {
                                    vm.onPageFinished(url, view.title)
                                    // The WebView writes cookies to disk only every ~30 s: a sign-in followed by closing the app
                                    // (swiped away, killed in the background) would be lost. Save them as soon as a page is in.
                                    CookieManager.getInstance().flush()
                                    // Document-start scripts already ran for this
                                    // navigation in every frame; injecting them
                                    // again only re-parsed them (their guards
                                    // no-opped). Only inject what was not
                                    // registered at creation — e.g. Shields
                                    // switched on since — and just trigger a
                                    // sniff scan instead of resending the script.
                                    if (silent && !pageHost.silentAtStart) view.evaluateJavascript(SILENT_JS, null)
                                    if (pageHost.sniffAtStart) {
                                        view.evaluateJavascript("window.__qtScan&&window.__qtScan();", null)
                                    } else {
                                        view.evaluateJavascript(SNIFF_JS, null)
                                    }
                                    if (!silent) {
                                        if (!pageHost.fingerprintAtStart &&
                                            Shields.settings.value.enabled && Shields.settings.value.fingerprintProtection
                                        ) {
                                            view.evaluateJavascript(Shields.FINGERPRINT_JS, null)
                                        }
                                        if (!pageHost.cosmeticAtStart &&
                                            Shields.settings.value.enabled && Shields.settings.value.blockAdsTrackers
                                        ) {
                                            view.evaluateJavascript(Shields.cosmeticScript(), null)
                                        }
                                        injectExtensions(view, url, pageHost)
                                    }
                                    grabHtml(view, vm)
                                    // Players often inject their config a moment after load.
                                    view.postDelayed({ if (view.url == url) grabHtml(view, vm) }, 2500)
                                }

                                override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                                    pageHost.host = Urls.host(url)
                                    vm.onUrlChanged(url, view.title)
                                    // SPA route changes: run content scripts for the new URL (guarded against repeats).
                                    if (!silent) injectExtensions(view, url, pageHost)
                                    vm.onNavState(view.canGoBack(), view.canGoForward())
                                    view.postDelayed({ if (view.url == url) grabHtml(view, vm) }, 1500)
                                }

                                // Called on a network thread: never touch the WebView here (v1.2.0 crash).
                                // pageHost is kept current by the UI thread; StateFlow updates are thread-safe.
                                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                                    runCatching {
                                        val uri = request.url
                                        val u = uri.toString()
                                        // Host/path come from the Uri Android already
                                        // parsed; re-parsing the string per request
                                        // (per media segment) was pure overhead.
                                        val host = uri.host?.lowercase()
                                        val path = uri.path.orEmpty().lowercase()
                                        if (!request.isForMainFrame) {
                                            // Extension DNR/webRequest rules first; an
                                            // explicit extension allow beats Shields.
                                            // The decision is host-indexed, so a segment
                                            // to an unrelated CDN costs a few lookups,
                                            // while a rule targeting that host still
                                            // blocks/allows it exactly as before.
                                            val extDecision = ExtensionRuntime.networkDecision(u, pageHost.host, host)
                                            val blocked = when {
                                                extDecision == false -> false
                                                extDecision == true -> true
                                                // Media fast path: Shields never blocks
                                                // media (segments/manifests included),
                                                // so skip its marker scans entirely.
                                                host == null || Shields.isMediaPath(path) -> false
                                                else -> Shields.shouldBlock(
                                                    host, path,
                                                    uri.encodedQuery.orEmpty().lowercase(),
                                                    pageHost.host,
                                                )
                                            }
                                            if (blocked) {
                                                vm.onBlocked()
                                                return@runCatching WebResourceResponse(
                                                    "text/plain", "utf-8", 403, "Blocked by Shields",
                                                    emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)),
                                                )
                                            }
                                        }
                                        if (path.substringAfterLast('.', "") in SNIFF_EXTENSIONS ||
                                            u.contains("mime_type=video_mp4") || u.contains(".mp4?") || u.contains(".m3u8?")
                                        ) {
                                            // Range/seek requests repeat the same media
                                            // URL; report each once per page load.
                                            val firstSeen = synchronized(pageHost.seenMedia) {
                                                if (pageHost.seenMedia.size > 128) pageHost.seenMedia.clear()
                                                pageHost.seenMedia.add(u)
                                            }
                                            if (firstSeen) vm.onMediaRequest(u)
                                        }
                                        null
                                    }.getOrNull()

                                // A dead renderer must not take the app down: rebuild the WebView
                                // and reload once; repeated crashes land on the start page instead.
                                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                                    view.post {
                                        rendererCrashes++
                                        if (rendererCrashes > 2) {
                                            home = true
                                            vm.onHome()
                                        }
                                        webViewGeneration++
                                    }
                                    return true
                                }
                            }
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView, newProgress: Int) = vm.onProgress(newProgress, view.canGoBack(), view.canGoForward())

                                override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
                                    // target=_blank links the user tapped open here; script pop-ups are dropped.
                                    val hit = view.hitTestResult
                                    val link = if (isUserGesture && (hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
                                            hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE)) hit.extra else null
                                    if (link != null && link.startsWith("http")) view.loadUrl(link)
                                    return false
                                }
                                override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                                    val decor = ctx.findActivity()?.window?.decorView as? FrameLayout ?: return
                                    decor.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                                    customView = view
                                    // A page's full-screen video keeps playing in picture-in-picture when the user leaves the app.
                                    if (!silent && koinPlayer.prefs.autoPip) { PipState.ratio.value = 16f / 9f; PipState.wanted.value = true }
                                }
                                override fun onHideCustomView() {
                                    val decor = ctx.findActivity()?.window?.decorView as? FrameLayout ?: return
                                    customView?.let { decor.removeView(it) }
                                    customView = null
                                    PipState.wanted.value = false
                                }
                            }
                            // The invisible page behind the share sheet never offers files (an ad could trigger one).
                            if (!silent) setDownloadListener { url, ua, disposition, mime, _ ->
                                vm.downloadFile(url, mime, URLUtil.guessFileName(url, disposition, mime))
                            }
                            if (silent && WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) WebViewCompat.setAudioMuted(this, true)
                            if (!home) {
                                val initial = ui.url.ifBlank { fallbackUrl }
                                applyUserAgent(this, initial)
                                loadUrl(initial)
                            }
                            webView = this
                        }
                    },
                    onRelease = { view ->
                        if (webView === view) webView = null
                        runCatching { view.stopLoading(); view.destroy() }
                    },
                )
              }
                if (home) BrowserHome(
                    sites = sites,
                    history = history,
                    onSearch = { address = ""; editing = true },
                    onOpen = { url -> navigateTo(url) },
                    onManage = onOpenSites,
                    onShields = { shieldsSheet = true },
                    onExtensions = { extensionsSheet = true },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            // Own bar under the page (never over it), so page elements and ad overlays can't steal the tap.
            AnimatedVisibility(canDownload, enter = expandVertically(), exit = shrinkVertically()) {
                Row(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val d = ui.pageMedia?.durationSec ?: ui.mainVideo?.duration?.takeIf { it > 0 }
                    Column(Modifier.weight(1f)) {
                        val instagramPost = ui.mainVideo == null && ui.pageMedia == null &&
                            com.vidgrab.app.core.extractor.InstagramReader.shortcode(ui.url) != null
                        Text(if (instagramPost) "Download this post" else "Video found on this page", style = MaterialTheme.typography.labelLarge)
                        Text(
                            listOfNotNull(d?.let { Format.duration(it.toLong()) }, Urls.host(ui.url)).joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                        )
                    }
                    PillButton("Download", { vm.download(isNative) }, icon = QtIcons.Download)
                }
            }
            Spacer(if (isTab) Modifier.height(com.vidgrab.app.core.designsystem.LocalBottomBarHeight.current) else Modifier.navigationBarsPadding())
        }
    }

    if (shieldsSheet) {
        ShieldsSheet(
            host = Urls.host(ui.url),
            blockedOnPage = ui.blockedOnPage,
            onDismiss = { shieldsSheet = false },
            onReload = { webView?.reload() },
            onSettingsChanged = {
                // Cookie rule applies to the live WebView; the rest applies on reload.
                webView?.let { wv ->
                    CookieManager.getInstance().setAcceptThirdPartyCookies(
                        wv, !(Shields.settings.value.enabled && Shields.settings.value.blockThirdPartyCookies),
                    )
                }
            },
        )
    }
    if (extensionsSheet) ExtensionsSheet(onDismiss = { extensionsSheet = false }, onReload = { webView?.reload() }, onOpenStore = { extensionsSheet = false; navigateTo("https://chromewebstore.google.com/") })

    // Leaving the browser or the app keeps the sessions too.
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) { CookieManager.getInstance().flush() }
    DisposableEffect(Unit) {
        onDispose {
            CookieManager.getInstance().flush()
            fetcher.webView = null
            vm.pageFetch = null
            webView?.run { runCatching { stopLoading(); destroy() } }
        }
    }
}

@Composable
private fun BrowserHome(
    sites: List<Site>,
    history: List<HistoryEntry>,
    onSearch: () -> Unit,
    onOpen: (String) -> Unit,
    onManage: () -> Unit,
    onShields: () -> Unit = {},
    onExtensions: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val shields by Shields.settings.collectAsStateWithLifecycle()
    val extensionCount = Extensions.list.collectAsStateWithLifecycle().value.count { it.enabled }
    val cs = MaterialTheme.colorScheme
    val shortcuts = remember(sites, history) {
        val seen = mutableSetOf<String>()
        val out = mutableListOf<Pair<String, String>>()
        (history.map { it.title to it.url } + sites.filterNot { it.builtIn }.map { it.name to it.url })
            .filter { it.second.startsWith("http") }
            .forEach { (name, url) ->
                val key = Urls.host(url) ?: url
                if (seen.add(key)) out += (name.ifBlank { key }) to url
            }
        out.take(8)
    }
    Column(
        modifier.background(cs.background).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(54.dp))
        GoogleWordmark()
        Spacer(Modifier.height(24.dp))
        HomeSearchBar(onSearch)
        Spacer(Modifier.height(34.dp))
        Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Shortcuts", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.weight(1f))
            Text(
                "Manage", style = MaterialTheme.typography.labelLarge, color = cs.primary,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onManage)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )
        }
        if (shortcuts.isEmpty()) {
            Row(Modifier.fillMaxWidth()) {
                AddShortcutTile(onManage, Modifier.weight(1f))
                repeat(3) { Spacer(Modifier.weight(1f)) }
            }
            Text(
                "Your saved sites and recent pages show up here",
                style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center, modifier = Modifier.padding(top = 12.dp),
            )
        } else {
            shortcuts.chunked(4).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    row.forEach { (label, url) -> Shortcut(label, url, onOpen, Modifier.weight(1f)) }
                    repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        Spacer(Modifier.height(28.dp))
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                .background(cs.surfaceContainer).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                QtIcons.Shield, null, Modifier.size(24.dp),
                tint = if (shields.enabled) cs.primary else cs.onSurfaceVariant,
            )
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(
                    if (shields.enabled) "Shields up" else "Shields off",
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    "${shields.totalBlocked} ads & trackers blocked",
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
                )
            }
            Text(
                "Extensions" + if (extensionCount > 0) " ($extensionCount)" else "",
                style = MaterialTheme.typography.labelLarge, color = cs.primary,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onExtensions)
                    .padding(horizontal = 8.dp, vertical = 12.dp),
            )
            Text(
                "Shields", style = MaterialTheme.typography.labelLarge, color = cs.primary,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onShields)
                    .padding(horizontal = 8.dp, vertical = 12.dp),
            )
        }
        Spacer(Modifier.height(48.dp))
    }
}

@Composable
private fun GoogleWordmark() {
    val letters = listOf(
        "G" to Color(0xFF4285F4), "o" to Color(0xFFEA4335), "o" to Color(0xFFFBBC05),
        "g" to Color(0xFF4285F4), "l" to Color(0xFF34A853), "e" to Color(0xFFEA4335),
    )
    Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        letters.forEach { (letter, color) ->
            Text(letter, color = color, fontSize = 42.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun HomeSearchBar(onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(26.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .pressable(scaleDown = 0.99f, onClick = onClick).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(QtIcons.Search, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            "Search Google or type a URL", style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
            modifier = Modifier.weight(1f).padding(start = 12.dp),
        )
    }
}

@Composable
private fun Shortcut(label: String, url: String, onOpen: (String) -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.clip(RoundedCornerShape(16.dp)).clickable { onOpen(url) }.padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ShortcutIcon(label, url)
        Text(
            label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun ShortcutIcon(label: String, url: String) {
    val cs = MaterialTheme.colorScheme
    val spec = brandFor(label.ifBlank { url }) ?: brandFor(url)
    val icon = spec?.icon
    val tint = spec?.tint ?: cs.onSurfaceVariant
    Box(
        Modifier.size(48.dp).clip(CircleShape)
            .background(spec?.background ?: SolidColor(cs.surfaceContainerHigh)),
        contentAlignment = Alignment.Center,
    ) {
        if (icon != null) Icon(icon, null, tint = tint, modifier = Modifier.size(24.dp))
        else Text(
            label.trim().take(1).uppercase(), style = MaterialTheme.typography.titleMedium,
            color = cs.onSurfaceVariant, fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun AddShortcutTile(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(48.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(QtIcons.Add, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
        }
        Text("Add", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 8.dp))
    }
}
