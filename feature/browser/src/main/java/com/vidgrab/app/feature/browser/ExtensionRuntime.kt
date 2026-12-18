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

    /** True = block, false = explicitly allow (beats Shields), null = no opinion. */
    fun networkDecision(url: String, pageHost: String?): Boolean? {
        val enabled = Extensions.list.value.filter { it.enabled }
        if (enabled.isEmpty()) return null
        var best: Pair<Int, Boolean>? = null // priority to block?
        enabled.forEach { ext ->
            (ext.dnrRules + dynamicRules[ext.id].orEmpty()).forEach { rule ->
                if (rule.matches(url, pageHost)) {
                    val block = rule.action == "block"
                    val cur = best
                    if (cur == null || rule.priority > cur.first ||
                        (rule.priority == cur.first && !block)
                    ) best = rule.priority to block
                }
            }
            webRequestPatterns[ext.id].orEmpty().forEach { pattern ->
                if (Extensions.matchesPattern(pattern, url)) {
                    val cur = best
                    if (cur == null || cur.first < 1) best = 1 to true
                }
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
                return (0 until a.length()).map { a.getString(it) }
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
            dynamicRules[extId] = parseDnrRules(rulesJson)
            persist("dnr:$extId", rulesJson)
        }

        @JavascriptInterface fun getDnr(extId: String): String =
            appContext?.getSharedPreferences("vidgrab_ext_runtime", Context.MODE_PRIVATE)
                ?.getString("dnr:$extId", "[]") ?: "[]"

        @JavascriptInterface fun registerWebRequest(extId: String, patternsJson: String) {
            val patterns = runCatching {
                JSONArray(patternsJson).let { a -> (0 until a.length()).map { a.getString(it) } }
            }.getOrDefault(emptyList())
            webRequestPatterns[extId] = (webRequestPatterns[extId].orEmpty() + patterns).distinct()
            persist("webreq:$extId", JSONArray(webRequestPatterns[extId]).toString())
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
    fun matches(url: String, pageHost: String?): Boolean {
        if (action != "block" && action != "allow" && action != "allowAllRequests") return false
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: return false
        fun domainMatch(list: List<String>, h: String?) =
            h != null && list.any { h == it.lowercase() || h.endsWith(".${it.lowercase()}") }
        if (domains.isNotEmpty() && !domainMatch(domains, pageHost?.lowercase())) return false
        if (domainMatch(excludedDomains, pageHost?.lowercase())) return false
        if (requestDomains.isNotEmpty() && !domainMatch(requestDomains, host)) return false
        if (domainMatch(excludedRequestDomains, host)) return false
        regexFilter?.let { return runCatching { Regex(it).containsMatchIn(url) }.getOrDefault(false) }
        urlFilter?.let { return urlFilterMatches(it, url) }
        return true
    }

    companion object {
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
            return runCatching { Regex(prefix + body + suffix, RegexOption.IGNORE_CASE).containsMatchIn(url) }
                .getOrDefault(false)
        }
    }
}
