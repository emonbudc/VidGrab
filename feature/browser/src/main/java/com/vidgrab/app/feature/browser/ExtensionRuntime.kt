package com.vidgrab.app.feature.browser

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Extension runtime, Phases 1-3 of the full-extension plan.
 *
 * Phase 1: chrome.runtime/storage/i18n + content<->background messaging.
 * Phase 2: each enabled extension with a background page/service worker gets
 *          a hidden WebView running its background scripts; MV3-style idle
 *          sleep (destroyed after 5 min quiet, woken by message/alarm),
 *          chrome.alarms, chrome.notifications, crash restart.
 * Phase 3: chrome.declarativeNetRequest (static rulesets from the manifest +
 *          dynamic rules set at runtime) and chrome.webRequest blocking
 *          listener patterns, enforced in shouldInterceptRequest.
 *
 * Honest limits: a hidden WebView is not a real service worker (timers may be
 * throttled when the app is backgrounded), and webRequest blocking is
 * pattern-based — the listener body cannot run synchronously on the network
 * thread, so a registered blocking listener blocks its URL patterns.
 */
object ExtensionRuntime {
    private val main: Handler by lazy { Handler(Looper.getMainLooper()) }
    private var appContext: Context? = null
    private var pageView: WebView? = null
    private val backgrounds = mutableMapOf<String, WebView>()
    private val lastActivity = mutableMapOf<String, Long>()
    private val restartCounts = mutableMapOf<String, Int>()
    private val alarmRunnables = mutableMapOf<String, Runnable>()

    /** Dynamic DNR rules per extension (persisted), set via updateDynamicRules. */
    private val dynamicRules = mutableMapOf<String, List<DnrRule>>()
    /** Blocking webRequest URL patterns per extension. */
    private val webRequestPatterns = mutableMapOf<String, List<String>>()
    /** Guards [dynamicRules]/[webRequestPatterns] writes against index rebuilds. */
    private val ruleLock = Any()

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        loadPersistedRules()
        main.postDelayed({ sleepIdleWorkers() }, 60_000)
    }

    fun attachPage(view: WebView) { pageView = view }

    /** Start/stop background workers to match the installed list. Call on UI thread. */
    fun syncWorkers(context: Context) {
        init(context)
        val wanted = Extensions.list.value.filter { it.enabled && it.backgroundScripts.isNotEmpty() }
        val wantedIds = wanted.map { it.id }.toSet()
        backgrounds.keys.filter { it !in wantedIds }.forEach { stopWorker(it) }
        wanted.forEach { ext ->
            if (ext.id !in backgrounds) startWorker(context, ext)
        }
    }

    private fun startWorker(context: Context, ext: BrowserExtension) {
        runCatching {
            val view = WebView(context)
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.addJavascriptInterface(Bridge(fromBackground = true), "VidGrabExt")
            view.webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(
                    view: WebView, detail: android.webkit.RenderProcessGoneDetail,
                ): Boolean {
                    // Crash restart, capped so a broken worker cannot loop forever.
                    val n = (restartCounts[ext.id] ?: 0) + 1
                    restartCounts[ext.id] = n
                    backgrounds.remove(ext.id)
                    if (n <= 3) main.postDelayed({ syncWorkers(context) }, 2_000)
                    return true
                }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) = Unit
            }
            backgrounds[ext.id] = view
            lastActivity[ext.id] = System.currentTimeMillis()
            val dir = File(Extensions.rootDir(), ext.id)
            val scripts = ext.backgroundScripts.mapNotNull { path ->
                runCatching { File(dir, path).readText() }.getOrNull()
            }
            val installedReason = consumeInstalledReason(ext)
            val html = "<html><head><meta charset=utf-8></head><body><script>" +
                Extensions.chromeShimJs() +
                "\nwindow.__vgExtId=${JSONObject.quote(ext.id)};" +
                "\nwindow.chrome=window.__vgMakeChrome(${JSONObject.quote(ext.id)});" +
                "\nwindow.browser=window.chrome;window.self=window;" +
                "\nwindow.importScripts=function(){for(var i=0;i<arguments.length;i++){" +
                "var code=VidGrabExt.readFile(window.__vgExtId,arguments[i]);" +
                "if(code)(0,eval)(code);}};" +
                scripts.joinToString("\n") { "\ntry{\n$it\n}catch(e){console.warn('VidGrab background ${ext.id}',e);}" } +
                (installedReason?.let {
                    "\ntry{window.__vgFireInstalled&&window.__vgFireInstalled(${JSONObject.quote(it)});}catch(e){}"
                } ?: "") +
                "\n</script></body></html>"
            view.loadDataWithBaseURL("https://extension.vidgrab/${ext.id}/", html, "text/html", "utf-8", null)
        }
    }

    private fun stopWorker(id: String) {
        backgrounds.remove(id)?.let { runCatching { it.stopLoading(); it.destroy() } }
        lastActivity.remove(id)
    }

    private fun sleepIdleWorkers() {
        val now = System.currentTimeMillis()
        backgrounds.keys.filter { now - (lastActivity[it] ?: now) > 5 * 60_000 }
            .forEach { stopWorker(it) }
        main.postDelayed({ sleepIdleWorkers() }, 60_000)
    }

    private fun wake(extId: String) {
        lastActivity[extId] = System.currentTimeMillis()
        if (extId in backgrounds) return
        val ctx = appContext ?: return
        Extensions.list.value.firstOrNull { it.id == extId && it.enabled }
            ?.let { startWorker(ctx, it) }
    }

    private fun consumeInstalledReason(ext: BrowserExtension): String? {
        val prefs = appContext?.getSharedPreferences("vidgrab_ext_runtime", Context.MODE_PRIVATE) ?: return null
        val key = "seenVersion:${ext.id}"
        val seen = prefs.getString(key, null)
        if (seen == ext.version) return null
        prefs.edit().putString(key, ext.version).apply()
        return if (seen == null) "install" else "update"
    }

    // ---- Phase 3: network decisions (called on the network thread) ----

    /**
     * Host-indexed view of every enabled extension's network rules.
     * Rules that can only match one host family (requestDomains, a
     * `||host^`/`||host/…` urlFilter, a host-scoped webRequest pattern)
     * sit under that host; everything else is unindexed and is
     * checked for every request, exactly as before. A media segment to
     * an unrelated CDN therefore costs a few set lookups instead of a
     * scan of every rule an ad-blocker installed — while a rule that
     * really does target that host still blocks/allows it.
     */
    private class RuleIndex(
        /** The exact rule lists this index was built from (identity-checked). */
        val sources: List<RuleSource>,
        val byHost: Map<String, List<DnrRule>>,
        val patternsByHost: Map<String, List<String>>,
        val unindexed: List<DnrRule>,
        val unindexedPatterns: List<String>,
    )

    private class RuleSource(
        val extId: String,
        val staticRules: List<DnrRule>,
        val dynamicRules: List<DnrRule>?,
        val patterns: List<String>?,
    )

    @Volatile private var ruleIndex: RuleIndex? = null

    /** Index for the currently enabled extensions, rebuilt only when a rule list changes. */
    private fun currentIndex(): RuleIndex? {
        val enabled = Extensions.list.value.filter { it.enabled }
        if (enabled.isEmpty()) return null
        ruleIndex?.let { cached ->
            if (cached.sources.size == enabled.size &&
                cached.sources.zip(enabled).all { (src, ext) ->
                    src.extId == ext.id && src.staticRules === ext.dnrRules &&
                        src.dynamicRules === dynamicRules[ext.id] &&
                        src.patterns === webRequestPatterns[ext.id]
                }
            ) return cached
        }
        synchronized(ruleLock) {
            // Re-read inside the lock so a concurrent updateDnr is not lost.
            val sources = enabled.map { ext ->
                RuleSource(ext.id, ext.dnrRules, dynamicRules[ext.id], webRequestPatterns[ext.id])
            }
            ruleIndex?.let { cached ->
                if (cached.sources.size == sources.size &&
                    cached.sources.zip(sources).all { (a, b) ->
                        a.extId == b.extId && a.staticRules === b.staticRules &&
                            a.dynamicRules === b.dynamicRules && a.patterns === b.patterns
                    }
                ) return cached
            }
            val byHost = mutableMapOf<String, MutableList<DnrRule>>()
            val patternsByHost = mutableMapOf<String, MutableList<String>>()
            val unindexed = mutableListOf<DnrRule>()
            val unindexedPatterns = mutableListOf<String>()
            sources.forEach { src ->
                (src.staticRules + src.dynamicRules.orEmpty()).forEach { rule ->
                    val hosts = rule.indexHosts()
                    if (hosts == null) unindexed += rule
                    else hosts.forEach { byHost.getOrPut(it) { mutableListOf() } += rule }
                }
                src.patterns.orEmpty().forEach { pattern ->
                    val host = patternIndexHost(pattern)
                    if (host == null) unindexedPatterns += pattern
                    else patternsByHost.getOrPut(host) { mutableListOf() } += pattern
                }
            }
            return RuleIndex(sources, byHost, patternsByHost, unindexed, unindexedPatterns)
                .also { ruleIndex = it }
        }
    }

    /** Host a webRequest match pattern is scoped to, or null when it can match any host. */
    private fun patternIndexHost(pattern: String): String? {
        val rest = pattern.substringAfter("://", "")
        if (rest.isEmpty()) return null // <all_urls> and glob fallbacks
        val host = rest.substringBefore('/').lowercase()
        return when {
            host.isEmpty() || host == "*" -> null
            host.startsWith("*.") && '*' !in host.drop(2) -> host.drop(2)
            '*' in host -> null
            else -> host
        }
    }

    /**
     * True = block, false = explicitly allow (beats Shields), null = no opinion.
     * [requestHost] lets the caller pass the host it already parsed.
     */
    fun networkDecision(url: String, pageHost: String?, requestHost: String? = null): Boolean? {
        val index = currentIndex() ?: return null
        val host = (requestHost ?: runCatching { java.net.URI(url).host }.getOrNull())
            ?.lowercase()
        val page = pageHost?.lowercase()
        var best: Pair<Int, Boolean>? = null // priority to block?
        fun consider(rule: DnrRule) {
            if (rule.matches(url, page, host)) {
                val block = rule.action == "block"
                val cur = best
                if (cur == null || rule.priority > cur.first ||
                    (rule.priority == cur.first && !block)
                ) best = rule.priority to block
            }
        }
        fun considerPattern(pattern: String) {
            if (Extensions.matchesPattern(pattern, url)) {
                val cur = best
                if (cur == null || cur.first < 1) best = 1 to true
            }
        }
        index.unindexed.forEach(::consider)
        index.unindexedPatterns.forEach(::considerPattern)
        if (host != null && (index.byHost.isNotEmpty() || index.patternsByHost.isNotEmpty())) {
            // Indexed rules live under a parent domain of the request host.
            // The same rule can sit under two suffixes (requestDomains
            // listing both) — evaluate it once.
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<DnrRule, Boolean>())
            var suffix: String = host
            while (true) {
                index.byHost[suffix]?.forEach { if (seen.add(it)) consider(it) }
                index.patternsByHost[suffix]?.forEach(::considerPattern)
                val dot = suffix.indexOf('.')
                if (dot < 0) break
                suffix = suffix.substring(dot + 1)
            }
        }
        return best?.second
    }

    private fun loadPersistedRules() {
        val prefs = appContext?.getSharedPreferences("vidgrab_ext_runtime", Context.MODE_PRIVATE) ?: return
        prefs.all.forEach { (key, value) ->
            if (key.startsWith("dnr:") && value is String) {
                dynamicRules[key.removePrefix("dnr:")] = parseDnrRules(value)
            }
            if (key.startsWith("webreq:") && value is String) {
                webRequestPatterns[key.removePrefix("webreq:")] =
                    runCatching { JSONArray(value).let { a -> (0 until a.length()).map { a.getString(it) } } }
                        .getOrDefault(emptyList())
            }
        }
    }

    private fun persist(key: String, value: String) {
        appContext?.getSharedPreferences("vidgrab_ext_runtime", Context.MODE_PRIVATE)
            ?.edit()?.putString(key, value)?.apply()
    }

    fun parseDnrRules(json: String): List<DnrRule> = runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val condition = o.optJSONObject("condition") ?: JSONObject()
            fun strings(key: String): List<String> {
                val a = condition.optJSONArray(key) ?: return emptyList()
                // Domain lists are compared against lower-case hosts on the
                // network thread; normalise once here instead of per request.
                return (0 until a.length()).map { a.getString(it).lowercase() }
            }
            DnrRule(
                priority = o.optInt("priority", 1),
                action = o.optJSONObject("action")?.optString("type") ?: "block",
                urlFilter = condition.optString("urlFilter").ifBlank { null },
                regexFilter = condition.optString("regexFilter").ifBlank { null },
                domains = strings("domains") + strings("initiatorDomains"),
                excludedDomains = strings("excludedDomains") + strings("excludedInitiatorDomains"),
                requestDomains = strings("requestDomains"),
                excludedRequestDomains = strings("excludedRequestDomains"),
            )
        }
    }.getOrDefault(emptyList())

    /** JavascriptInterface exposed to pages and background workers as VidGrabExt. */
    class Bridge(private val fromBackground: Boolean) {
        private fun storage() =
            appContext!!.getSharedPreferences("vidgrab_ext_storage", Context.MODE_PRIVATE)

        @JavascriptInterface fun storageGet(key: String): String? = storage().getString(key, null)
        @JavascriptInterface fun storageSet(key: String, value: String) {
            storage().edit().putString(key, value).apply()
            broadcastStorageChanged(key, value)
        }
        @JavascriptInterface fun storageRemove(key: String) {
            storage().edit().remove(key).apply()
            broadcastStorageChanged(key, null)
        }

        @JavascriptInterface fun readFile(extId: String, path: String): String? {
            if (path.contains("..")) return null
            return runCatching { File(File(Extensions.rootDir(), extId), path).readText() }.getOrNull()
        }

        /** Content <-> background messaging. cbId -1 means no response wanted. */
        @JavascriptInterface fun sendMessage(extId: String, json: String, cbId: Int) {
            main.post {
                if (fromBackground) {
                    dispatchToPage(extId, json, cbId)
                } else {
                    wake(extId)
                    // Give a just-woken worker a moment to register listeners.
                    main.postDelayed({ dispatchToBackground(extId, json, cbId) }, if (extId in backgrounds) 0 else 600)
                }
            }
        }

        @JavascriptInterface fun respondToPage(cbId: Int, json: String) {
            main.post {
                pageView?.evaluateJavascript(
                    "window.__vgResolveCallback&&window.__vgResolveCallback($cbId,${JSONObject.quote(json)});", null,
                )
            }
        }

        @JavascriptInterface fun respondToBackground(extId: String, cbId: Int, json: String) {
            main.post {
                backgrounds[extId]?.evaluateJavascript(
                    "window.__vgResolveCallback&&window.__vgResolveCallback($cbId,${JSONObject.quote(json)});", null,
                )
            }
        }

        @JavascriptInterface fun updateDnr(extId: String, rulesJson: String) {
            synchronized(ruleLock) { dynamicRules[extId] = parseDnrRules(rulesJson) }
            persist("dnr:$extId", rulesJson)
        }

        @JavascriptInterface fun getDnr(extId: String): String =
            appContext?.getSharedPreferences("vidgrab_ext_runtime", Context.MODE_PRIVATE)
                ?.getString("dnr:$extId", "[]") ?: "[]"

        @JavascriptInterface fun registerWebRequest(extId: String, patternsJson: String) {
            val patterns = runCatching {
                JSONArray(patternsJson).let { a -> (0 until a.length()).map { a.getString(it) } }
            }.getOrDefault(emptyList())
            val merged = synchronized(ruleLock) {
                (webRequestPatterns[extId].orEmpty() + patterns).distinct()
                    .also { webRequestPatterns[extId] = it }
            }
            persist("webreq:$extId", JSONArray(merged).toString())
        }

        @JavascriptInterface fun alarm(extId: String, name: String, delayMs: Long, periodMs: Long) {
            main.post {
                val key = "$extId:$name"
                alarmRunnables.remove(key)?.let { main.removeCallbacks(it) }
                lateinit var runnable: Runnable
                runnable = Runnable {
                    wake(extId)
                    main.postDelayed({
                        backgrounds[extId]?.evaluateJavascript(
                            "window.__vgFireAlarm&&window.__vgFireAlarm(${JSONObject.quote(name)});", null,
                        )
                    }, 400)
                    if (periodMs > 0) main.postDelayed(runnable, periodMs)
                    else alarmRunnables.remove(key)
                }
                alarmRunnables[key] = runnable
                main.postDelayed(runnable, delayMs.coerceAtLeast(0))
            }
        }

        @JavascriptInterface fun clearAlarm(extId: String, name: String) {
            main.post {
                alarmRunnables.remove("$extId:$name")?.let { main.removeCallbacks(it) }
            }
        }

        @JavascriptInterface fun notify(extId: String, title: String, message: String) {
            val ctx = appContext ?: return
            runCatching {
                val manager = ctx.getSystemService(NotificationManager::class.java)
                manager.createNotificationChannel(
                    NotificationChannel("vidgrab_extensions", "Extensions", NotificationManager.IMPORTANCE_DEFAULT),
                )
                val notification = NotificationCompat.Builder(ctx, "vidgrab_extensions")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(title.ifBlank { "Extension" })
                    .setContentText(message)
                    .setAutoCancel(true)
                    .build()
                manager.notify((extId + title).hashCode(), notification)
            }
        }

        private fun dispatchToBackground(extId: String, json: String, cbId: Int) {
            lastActivity[extId] = System.currentTimeMillis()
            backgrounds[extId]?.evaluateJavascript(
                "window.__vgDispatchMessage&&window.__vgDispatchMessage(${JSONObject.quote(json)},$cbId,true);", null,
            ) ?: respondToPage(cbId, "null")
        }

        private fun dispatchToPage(extId: String, json: String, cbId: Int) {
            pageView?.evaluateJavascript(
                "window.__vgDispatchMessage&&window.__vgDispatchMessage(${JSONObject.quote(json)},$cbId,false);", null,
            ) ?: respondToBackground(extId, cbId, "null")
        }

        private fun broadcastStorageChanged(key: String, value: String?) {
            val extId = key.substringBefore(':')
            val js = "window.__vgStorageChanged&&window.__vgStorageChanged(" +
                "${JSONObject.quote(key)},${value?.let { JSONObject.quote(it) } ?: "null"});"
            main.post {
                pageView?.evaluateJavascript(js, null)
                backgrounds[extId]?.evaluateJavascript(js, null)
            }
        }
    }
}

/** One declarativeNetRequest rule (the subset ad-blockers rely on). */
data class DnrRule(
    val priority: Int = 1,
    val action: String = "block",
    val urlFilter: String? = null,
    val regexFilter: String? = null,
    val domains: List<String> = emptyList(),
    val excludedDomains: List<String> = emptyList(),
    val requestDomains: List<String> = emptyList(),
    val excludedRequestDomains: List<String> = emptyList(),
) {
    fun matches(url: String, pageHost: String?): Boolean =
        matches(url, pageHost?.lowercase(), runCatching { java.net.URI(url).host?.lowercase() }.getOrNull())

    /**
     * [matches] with hosts already parsed/lower-cased by the caller, so a
     * request checked against many rules pays for one URI parse, not one
     * per rule. Domain lists are lower-case (see parseDnrRules).
     */
    fun matches(url: String, pageHost: String?, host: String?): Boolean {
        if (action != "block" && action != "allow" && action != "allowAllRequests") return false
        if (host == null) return false
        fun domainMatch(list: List<String>, h: String?) =
            h != null && list.any { d ->
                h == d || (h.length > d.length && h.endsWith(d) && h[h.length - d.length - 1] == '.')
            }
        if (domains.isNotEmpty() && !domainMatch(domains, pageHost)) return false
        if (domainMatch(excludedDomains, pageHost)) return false
        if (requestDomains.isNotEmpty() && !domainMatch(requestDomains, host)) return false
        if (domainMatch(excludedRequestDomains, host)) return false
        regexFilter?.let { return runCatching { compiled(it).containsMatchIn(url) }.getOrDefault(false) }
        urlFilter?.let { return urlFilterMatches(it, url) }
        return true
    }

    /**
     * Host families this rule can possibly match, for the network index,
     * or null when it could match any host and must always be checked.
     * Conservative on purpose: anything not provably host-scoped (regex
     * filters, bare `||host` with no separator, wildcards in the host)
     * stays unindexed so matching behaviour is unchanged.
     */
    fun indexHosts(): List<String>? {
        if (requestDomains.isNotEmpty()) return requestDomains
        val filter = urlFilter ?: return null
        if (regexFilter != null || !filter.startsWith("||")) return null
        val rest = filter.drop(2)
        val end = rest.indexOfFirst { it == '^' || it == '/' || it == '|' }
        if (end <= 0) return null
        val host = rest.substring(0, end).lowercase()
        if (!host.all { it.isLetterOrDigit() || it == '-' || it == '.' } || '.' !in host) return null
        return listOf(host)
    }

    companion object {
        /**
         * Compiled rule patterns. Compiling a Regex per rule per request
         * was the real cost of a large ad-block ruleset; the pattern set
         * is fixed between rule updates, so cache it (bounded, cleared
         * wholesale when full — a rebuild is only a recompile).
         */
        private val compiledCache = java.util.concurrent.ConcurrentHashMap<String, Regex>()

        private fun compiled(pattern: String, ignoreCase: Boolean = false): Regex {
            val key = if (ignoreCase) "i:$pattern" else pattern
            compiledCache[key]?.let { return it }
            if (compiledCache.size > 1024) compiledCache.clear()
            val regex = if (ignoreCase) Regex(pattern, RegexOption.IGNORE_CASE) else Regex(pattern)
            return compiledCache.putIfAbsent(key, regex) ?: regex
        }

        /** Chrome urlFilter syntax: * wildcard, ^ separator, | / || anchors. */
        fun urlFilterMatches(filter: String, url: String): Boolean {
            var pattern = filter
            var prefix = ""
            var suffix = ""
            when {
                pattern.startsWith("||") -> { prefix = "^[a-z]+://([^/]*\\.)?"; pattern = pattern.drop(2) }
                pattern.startsWith("|") -> { prefix = "^"; pattern = pattern.drop(1) }
            }
            if (pattern.endsWith("|")) { suffix = "$"; pattern = pattern.dropLast(1) }
            val body = pattern.split('*').joinToString(".*") { part ->
                part.split('^').joinToString("[^a-zA-Z0-9_\\-.%]") { Regex.escape(it) }
            }
            return runCatching { compiled(prefix + body + suffix, ignoreCase = true).containsMatchIn(url) }
                .getOrDefault(false)
        }
    }
}
