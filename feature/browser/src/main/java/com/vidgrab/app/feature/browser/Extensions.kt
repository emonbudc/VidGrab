package com.vidgrab.app.feature.browser

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Browser extensions for the in-app browser.
 *
 * What runs: WebExtension/Chromium extension packages (.zip/.xpi/.crx) and
 * userscripts (.user.js). Their content scripts (JS + CSS) are injected into
 * matching pages, with a small chrome.* compatibility shim (runtime id,
 * storage.local, i18n fallback, sendMessage no-op).
 *
 * What cannot run in an Android WebView — stated honestly in the UI and the
 * release notes: background pages / MV3 service workers, browser-action popups,
 * devtools panels, and native messaging. Extensions that are mostly content
 * scripts (dark-mode, reader, download helpers, site tweaks, many ad/content
 * blockers' page rules) work; extensions that live in their background worker
 * will install but only their content-script part runs.
 *
 * Owner decision: all extensions are allowed — any source (file, direct URL,
 * Chrome Web Store link), no allow-list and no permission gate. The install
 * screen still shows the permissions the package declares.
 */
data class BrowserExtension(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val enabled: Boolean = true,
    /** Where it came from: "File", a URL host, or "Chrome Web Store". */
    val source: String,
    val permissions: List<String> = emptyList(),
    /** True when the package declares a background page/service worker. */
    val hasBackground: Boolean = false,
    val contentScripts: List<ContentScript> = emptyList(),
    /** Background script files run by ExtensionRuntime (Phase 2). */
    val backgroundScripts: List<String> = emptyList(),
    /** Static declarativeNetRequest rules from the manifest (Phase 3). */
    val dnrRules: List<DnrRule> = emptyList(),
)

data class ContentScript(
    val matches: List<String>,
    val jsFiles: List<String>,
    val cssFiles: List<String>,
    val runAtStart: Boolean = false,
)

object Extensions {
    private val _list = MutableStateFlow<List<BrowserExtension>>(emptyList())
    val list: StateFlow<List<BrowserExtension>> = _list
    private var appContext: Context? = null

    private fun root(): File = File(appContext!!.filesDir, "extensions").apply { mkdirs() }
    fun rootDir(): File = root()
    fun chromeShimJs(): String = CHROME_SHIM
    private fun metaFile(): File = File(root(), "installed.json")

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        _list.value = loadMeta().map { backfillFromManifest(it) }
    }

    /** Older installs predate background/DNR fields: re-read their manifest. */
    private fun backfillFromManifest(ext: BrowserExtension): BrowserExtension {
        if (ext.backgroundScripts.isNotEmpty() || ext.dnrRules.isNotEmpty()) return ext
        val dir = File(root(), ext.id)
        val manifest = runCatching { JSONObject(File(dir, "manifest.json").readText()) }.getOrNull()
            ?: return ext
        return ext.copy(
            hasBackground = manifest.has("background"),
            backgroundScripts = manifestBackgroundScripts(manifest, dir),
            dnrRules = manifestDnrRules(manifest, dir),
        )
    }

    private fun loadMeta(): List<BrowserExtension> {
        val f = metaFile()
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).map { i -> parseMeta(arr.getJSONObject(i)) }
                .filter { File(root(), it.id).isDirectory }
        }.getOrDefault(emptyList())
    }

    private fun saveMeta() {
        val arr = JSONArray()
        _list.value.forEach { ext ->
            arr.put(JSONObject().apply {
                put("id", ext.id); put("name", ext.name); put("version", ext.version)
                put("description", ext.description); put("enabled", ext.enabled)
                put("source", ext.source); put("hasBackground", ext.hasBackground)
                put("backgroundScripts", JSONArray(ext.backgroundScripts))
                put("permissions", JSONArray(ext.permissions))
                put("contentScripts", JSONArray().apply {
                    ext.contentScripts.forEach { cs ->
                        put(JSONObject().apply {
                            put("matches", JSONArray(cs.matches))
                            put("js", JSONArray(cs.jsFiles))
                            put("css", JSONArray(cs.cssFiles))
                            put("runAtStart", cs.runAtStart)
                        })
                    }
                })
            })
        }
        runCatching { metaFile().writeText(arr.toString()) }
    }

    private fun parseMeta(o: JSONObject): BrowserExtension {
        fun strings(a: JSONArray?) = (0 until (a?.length() ?: 0)).map { a!!.getString(it) }
        val scripts = o.optJSONArray("contentScripts")
        return BrowserExtension(
            id = o.getString("id"), name = o.optString("name"), version = o.optString("version"),
            description = o.optString("description"), enabled = o.optBoolean("enabled", true),
            source = o.optString("source"), hasBackground = o.optBoolean("hasBackground"),
            backgroundScripts = strings(o.optJSONArray("backgroundScripts")),
            permissions = strings(o.optJSONArray("permissions")),
            contentScripts = (0 until (scripts?.length() ?: 0)).map { i ->
                val cs = scripts!!.getJSONObject(i)
                ContentScript(
                    matches = strings(cs.optJSONArray("matches")),
                    jsFiles = strings(cs.optJSONArray("js")),
                    cssFiles = strings(cs.optJSONArray("css")),
                    runAtStart = cs.optBoolean("runAtStart"),
                )
            },
        )
    }

    fun setEnabled(id: String, enabled: Boolean) {
        _list.value = _list.value.map { if (it.id == id) it.copy(enabled = enabled) else it }
        saveMeta()
    }

    fun remove(id: String) {
        File(root(), id).deleteRecursively()
        _list.value = _list.value.filterNot { it.id == id }
        saveMeta()
    }

    /** Install from raw package bytes. [fileName] decides zip vs userscript. */
    suspend fun installBytes(bytes: ByteArray, fileName: String, source: String): Result<BrowserExtension> =
        withContext(Dispatchers.IO) {
            runCatching {
                val ext = if (fileName.endsWith(".user.js", true) || looksLikeUserscript(bytes)) {
                    installUserscript(bytes.decodeToString(), source)
                } else {
                    installPackage(bytes, source)
                }
                _list.value = _list.value.filterNot { it.id == ext.id } + ext
                saveMeta()
                ext
            }
        }

    /** Install from a direct URL, or a Chrome Web Store / AMO page link. */
    suspend fun installFromUrl(rawUrl: String): Result<BrowserExtension> = withContext(Dispatchers.IO) {
        runCatching {
            val url = rawUrl.trim()
            val storeId = chromeWebStoreId(url)
            val (downloadUrl, source, name) = when {
                storeId != null -> Triple(crxDownloadUrls(storeId).first(), "Chrome Web Store", "$storeId.crx")
                url.startsWith("http") -> Triple(
                    url,
                    runCatching { java.net.URI(url).host }.getOrNull() ?: "URL",
                    url.substringAfterLast('/').substringBefore('?').ifBlank { "extension.zip" },
                )
                else -> error("Paste a direct .zip/.xpi/.crx/.user.js link or a Chrome Web Store link")
            }
            // Store downloads: try each endpoint variant until a real package
            // (CRX/ZIP magic) arrives. Google answers stale prodversion or a
            // mobile UA with an empty/XML body, which used to surface as the
            // misleading "No manifest.json" error for every extension.
            val candidates = if (storeId != null) crxDownloadUrls(storeId) else listOf(downloadUrl)
            var lastError: Throwable? = null
            for (candidate in candidates) {
                try {
                    val bytes = download(candidate)
                    if (storeId != null && !isPackageBytes(bytes)) error("Store returned no package (empty or blocked response)")
                    return@runCatching installBytes(bytes, name, source).getOrThrow()
                } catch (e: Throwable) { lastError = e }
            }
            throw lastError ?: error("Extension download failed")
        }
    }

    private fun download(url: String): ByteArray {
        var current = url
        repeat(6) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000; readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", DESKTOP_USER_AGENT)
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location") ?: error("Download failed (redirect without location)")
                current = java.net.URI(current).resolve(loc).toString()
                conn.disconnect()
            } else if (code == 204) {
                conn.disconnect(); error("Download failed (empty response)")
            } else if (code in 200..299) {
                val bytes = conn.inputStream.use { it.readBytes() }
                conn.disconnect()
                if (bytes.size > 64 * 1024 * 1024) error("Extension package is too large")
                return bytes
            } else {
                conn.disconnect()
                error("Download failed (HTTP $code)")
            }
        }
        error("Too many redirects")
    }

    /** CRX download endpoints, newest parameters first, legacy last. */
    fun crxDownloadUrls(id: String): List<String> {
        val x = "x=id%3D$id%26installsource%3Dondemand%26uc"
        return listOf(
            "https://clients2.google.com/service/update2/crx?response=redirect&os=win&arch=x64" +
                "&os_arch=x86_64&nacl_arch=x86-64&prod=chromiumcrx&prodchannel=unknown" +
                "&prodversion=140.0.0.0&acceptformat=crx2,crx3&$x",
            "https://update.googleapis.com/service/update2/crx?response=redirect&prod=chromiumcrx" +
                "&prodversion=140.0.0.0&acceptformat=crx2,crx3&$x",
            "https://clients2.google.com/service/update2/crx?response=redirect" +
                "&prodversion=140.0&acceptformat=crx2,crx3&$x",
        )
    }

    /** True for CRX (Cr24) or ZIP (PK) package bytes. */
    fun isPackageBytes(bytes: ByteArray): Boolean =
        bytes.size > 4 && ((bytes[0] == 'C'.code.toByte() && bytes[1] == 'r'.code.toByte()) ||
            (bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()))

    /** chromewebstore.google.com/detail/<slug>/<id> or the old store URL. */
    fun chromeWebStoreId(url: String): String? {
        if (!url.contains("chromewebstore.google.com") && !url.contains("chrome.google.com/webstore")) return null
        return Regex("""[a-p]{32}""").find(url.substringAfterLast('/'))?.value
            ?: Regex("""/([a-p]{32})(?:[/?#]|$)""").find(url)?.groupValues?.get(1)
    }

    private fun looksLikeUserscript(bytes: ByteArray): Boolean =
        bytes.copyOf(minOf(4096, bytes.size)).decodeToString().contains("==UserScript==")

    private fun installUserscript(text: String, source: String): BrowserExtension {
        val meta = parseUserscriptMeta(text)
        val name = meta["name"]?.firstOrNull()?.takeIf { it.isNotBlank() } ?: "Userscript"
        val id = "user-" + UUID.nameUUIDFromBytes(name.toByteArray()).toString().take(12)
        val dir = File(root(), id).apply { deleteRecursively(); mkdirs() }
        File(dir, "script.user.js").writeText(text)
        val matches = (meta["match"].orEmpty() + meta["include"].orEmpty())
            .ifEmpty { listOf("*://*/*") }
        return BrowserExtension(
            id = id, name = name, version = meta["version"]?.firstOrNull().orEmpty(),
            description = meta["description"]?.firstOrNull().orEmpty(),
            source = source,
            permissions = meta["grant"].orEmpty(),
            contentScripts = listOf(ContentScript(matches, listOf("script.user.js"), emptyList())),
        )
    }

    fun parseUserscriptMeta(text: String): Map<String, List<String>> {
        val out = mutableMapOf<String, MutableList<String>>()
        var inside = false
        text.lineSequence().forEach { line ->
            val t = line.trim()
            if (t.contains("==UserScript==")) inside = true
            else if (t.contains("==/UserScript==")) inside = false
            else if (inside && t.startsWith("//")) {
                val body = t.removePrefix("//").trim()
                if (body.startsWith("@")) {
                    val key = body.substring(1).substringBefore(' ').substringBefore('\t').trim()
                    val value = body.substring(1 + key.length).trim()
                    out.getOrPut(key) { mutableListOf() } += value
                }
            }
        }
        return out
    }

    private fun installPackage(bytes: ByteArray, source: String): BrowserExtension {
        val zipBytes = stripCrxHeader(bytes)
        val staging = File(root(), "staging-" + UUID.randomUUID().toString().take(8))
        staging.mkdirs()
        try {
            ZipInputStream(zipBytes.inputStream()).use { zip ->
                var entry = zip.nextEntry
                var total = 0L
                while (entry != null) {
                    val name = entry.name.replace('\\', '/')
                    // Zip-slip guard: nothing may escape the staging folder.
                    if (!name.contains("..") && !name.startsWith("/")) {
                        val out = File(staging, name)
                        if (entry.isDirectory) out.mkdirs() else {
                            out.parentFile?.mkdirs()
                            out.outputStream().use { o ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = zip.read(buf); if (n < 0) break
                                    total += n
                                    if (total > 128L * 1024 * 1024) error("Extension package is too large")
                                    o.write(buf, 0, n)
                                }
                            }
                        }
                    }
                    entry = zip.nextEntry
                }
            }
            // manifest.json may sit at the root or one folder deep.
            val manifestFile = File(staging, "manifest.json").takeIf { it.exists() }
                ?: staging.walkTopDown().maxDepth(4).firstOrNull { it.name == "manifest.json" }
                ?: error("No manifest.json in this package — themes and non-extension files cannot be installed")
            val base = manifestFile.parentFile ?: staging
            val manifest = JSONObject(manifestFile.readText())
            val name = resolveManifestString(manifest.optString("name"), base)
                .ifBlank { "Extension" }
            val id = "ext-" + UUID.nameUUIDFromBytes(
                (name + manifest.optString("version")).toByteArray(),
            ).toString().take(12)
            val dir = File(root(), id)
            dir.deleteRecursively()
            base.copyRecursively(dir, overwrite = true)
            return BrowserExtension(
                id = id, name = name,
                version = manifest.optString("version"),
                description = resolveManifestString(manifest.optString("description"), base),
                source = source,
                permissions = manifestPermissions(manifest),
                hasBackground = manifest.has("background"),
                contentScripts = manifestContentScripts(manifest),
                backgroundScripts = manifestBackgroundScripts(manifest, dir),
                dnrRules = manifestDnrRules(manifest, dir),
            )
        } finally {
            staging.deleteRecursively()
        }
    }

    /** CRX2/CRX3 files are a signed header in front of a plain zip. */
    fun stripCrxHeader(bytes: ByteArray): ByteArray {
        if (bytes.size < 16 || bytes.decodeToString(0, 4) != "Cr24") return bytes
        fun le32(offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or ((bytes[offset + 3].toInt() and 0xFF) shl 24)
        val version = le32(4)
        val headerSize = when (version) {
            2 -> 16 + le32(8) + le32(12)
            3 -> 12 + le32(8)
            else -> return bytes
        }
        return if (headerSize in 1 until bytes.size) bytes.copyOfRange(headerSize, bytes.size) else bytes
    }

    private fun resolveManifestString(value: String, base: File): String {
        if (!value.startsWith("__MSG_") || !value.endsWith("__")) return value
        val key = value.removePrefix("__MSG_").removeSuffix("__")
        // Try the usual locales in order.
        for (locale in listOf("en", "en_US", "en_GB")) {
            val f = File(base, "_locales/$locale/messages.json")
            if (f.exists()) {
                val msg = runCatching {
                    JSONObject(f.readText()).optJSONObject(key)?.optString("message")
                }.getOrNull()
                if (!msg.isNullOrBlank()) return msg
            }
        }
        return key
    }

    private fun manifestPermissions(manifest: JSONObject): List<String> {
        val out = mutableListOf<String>()
        listOf("permissions", "host_permissions", "optional_permissions").forEach { key ->
            val arr = manifest.optJSONArray(key) ?: return@forEach
            for (i in 0 until arr.length()) {
                val v = arr.optString(i)
                if (v.isNotBlank()) out += v
            }
        }
        return out.distinct()
    }


    /** MV3 service_worker, MV2 background.scripts, or background.page scripts. */
    fun manifestBackgroundScripts(manifest: JSONObject, dir: File): List<String> {
        val bg = manifest.optJSONObject("background") ?: return emptyList()
        bg.optString("service_worker").takeIf { it.isNotBlank() }?.let { return listOf(it) }
        val scripts = bg.optJSONArray("scripts")
        if (scripts != null && scripts.length() > 0) {
            return (0 until scripts.length()).map { scripts.getString(it) }
        }
        val page = bg.optString("page")
        if (page.isNotBlank()) {
            val html = runCatching { File(dir, page).readText() }.getOrNull() ?: return emptyList()
            return Regex("<script[^>]+src=[\"']([^\"']+)[\"']")
                .findAll(html).map { it.groupValues[1] }.toList()
        }
        return emptyList()
    }

    /** Static declarative_net_request rule_resources from the manifest. */
    fun manifestDnrRules(manifest: JSONObject, dir: File): List<DnrRule> {
        val resources = manifest.optJSONObject("declarative_net_request")
            ?.optJSONArray("rule_resources") ?: return emptyList()
        val rules = mutableListOf<DnrRule>()
        for (i in 0 until resources.length()) {
            val res = resources.optJSONObject(i) ?: continue
            if (!res.optBoolean("enabled", true)) continue
            val path = res.optString("path")
            val text = runCatching { File(dir, path).readText() }.getOrNull() ?: continue
            rules += ExtensionRuntime.parseDnrRules(text)
        }
        return rules
    }

    private fun manifestContentScripts(manifest: JSONObject): List<ContentScript> {
        val arr = manifest.optJSONArray("content_scripts") ?: return emptyList()
        fun strings(o: JSONObject, key: String): List<String> {
            val a = o.optJSONArray(key) ?: return emptyList()
            return (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } }
        }
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            ContentScript(
                matches = strings(o, "matches").ifEmpty { listOf("*://*/*") },
                jsFiles = strings(o, "js"),
                cssFiles = strings(o, "css"),
                runAtStart = o.optString("run_at") == "document_start",
            )
        }
    }

    private val matchPatternRegex = Regex("""^(\*|https?|file|ftp)://([^/]*)(/.*)?$""")

    /** Compiled glob patterns, bounded like the DNR pattern cache. */
    private val globCache = java.util.concurrent.ConcurrentHashMap<String, Regex>()

    // WebExtension match pattern (scheme://host/path with wildcards) against a page URL.
    fun matchesPattern(pattern: String, url: String): Boolean {
        if (pattern == "<all_urls>") return url.startsWith("http")
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path.orEmpty().ifBlank { "/" }
        val m = matchPatternRegex.matchEntire(pattern.trim())
            ?: return globMatch(pattern, url)
        val (pScheme, pHost, pPath) = m.destructured
        if (pScheme != "*" && pScheme != scheme) return false
        if (pScheme == "*" && scheme != "http" && scheme != "https") return false
        val hostOk = when {
            pHost == "*" || pHost.isEmpty() -> true
            pHost.startsWith("*.") -> {
                val domain = pHost.substring(2)
                host == domain || host.endsWith(".$domain")
            }
            else -> host == pHost.lowercase()
        }
        if (!hostOk) return false
        return globMatch(pPath.ifBlank { "/*" }, path)
    }

    private fun globMatch(glob: String, value: String): Boolean {
        // This runs per webRequest pattern per network request; compiling
        // the glob every time dwarfed the match itself.
        val regex = globCache[glob] ?: run {
            if (globCache.size > 512) globCache.clear()
            val built = Regex(
                "^" + glob.split('*').joinToString(".*") { Regex.escape(it) } + "$",
                RegexOption.DOT_MATCHES_ALL,
            )
            globCache.putIfAbsent(glob, built) ?: built
        }
        return regex.matches(value)
    }

    /**
     * Built injection scripts by page URL, for the extension list they were
     * built from. Building one reads every matching content-script file
     * from disk; page-finished and every SPA history update asked for it,
     * so the same page paid that disk + string cost again and again.
     * Any install/enable/remove replaces [_list] and drops the cache.
     */
    @Volatile private var injectionCacheSource: List<BrowserExtension>? = null
    private val injectionCache = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, String?>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>) = size > 16
        },
    )

    /**
     * The JS to evaluate in [url]'s page: chrome.* shim + every enabled
     * extension's matching content scripts and CSS. Null when nothing applies.
     */
    fun injectionScript(url: String): String? {
        if (!url.startsWith("http")) return null
        val source = _list.value
        if (injectionCacheSource !== source) {
            synchronized(injectionCache) {
                if (injectionCacheSource !== source) {
                    injectionCache.clear()
                    injectionCacheSource = source
                }
            }
        }
        synchronized(injectionCache) {
            if (injectionCache.containsKey(url)) return injectionCache[url]
        }
        val built = buildInjectionScript(url, source)
        synchronized(injectionCache) {
            if (injectionCacheSource === source) injectionCache[url] = built
        }
        return built
    }

    private fun buildInjectionScript(url: String, source: List<BrowserExtension>): String? {
        val enabled = source.filter { it.enabled }
        if (enabled.isEmpty()) return null
        val parts = mutableListOf<String>()
        enabled.forEach { ext ->
            val dir = File(root(), ext.id)
            ext.contentScripts.forEach { cs ->
                if (cs.matches.none { matchesPattern(it, url) }) return@forEach
                cs.cssFiles.forEach { css ->
                    val text = runCatching { File(dir, css).readText() }.getOrNull() ?: return@forEach
                    parts += cssInjection(ext.id, text)
                }
                cs.jsFiles.forEach { js ->
                    val text = runCatching { File(dir, js).readText() }.getOrNull() ?: return@forEach
                    parts += "(function(chrome,browser){try{\n$text\n}catch(e){console.warn('VidGrab extension ${ext.id}',e);}})" +
                    "(window.__vgMakeChrome(${JSONObject.quote(ext.id)}),window.__vgMakeChrome(${JSONObject.quote(ext.id)}));"
                }
            }
        }
        if (parts.isEmpty()) return null
        val guard = "(function(){window.__vgExtDone=window.__vgExtDone||{};" +
            "var k=location.href;if(window.__vgExtDone[k])return false;window.__vgExtDone[k]=true;return true;})()"
        return "if($guard){\n" + CHROME_SHIM + "\n" + parts.joinToString("\n") + "\n}"
    }

    private fun cssInjection(extId: String, css: String): String {
        val quoted = JSONObject.quote(css)
        return "(function(){try{var s=document.createElement('style');" +
            "s.setAttribute('data-vidgrab-ext',${JSONObject.quote(extId)});" +
            "s.textContent=$quoted;(document.head||document.documentElement).appendChild(s);}catch(e){}})();"
    }

    /**
     * Minimal chrome.* surface for content scripts. storage.local is backed by
     * the VidGrabExt JavascriptInterface (per-extension namespaced keys).
     */
    private const val CHROME_SHIM = """
(function(){try{
 if(window.__vgExtShim)return; window.__vgExtShim=true;
 var msgListeners={},installedListeners=[],alarmListeners=[],storageListeners=[];
 var cbSeq=1,callbacks={};
 window.__vgResolveCallback=function(id,json){var cb=callbacks[id];delete callbacks[id];
   if(cb){try{cb(json==='null'||json===null?undefined:JSON.parse(json));}catch(e){cb(undefined);}}};
 window.__vgDispatchMessage=function(json,cbId,toBackground){
   var msg;try{msg=JSON.parse(json);}catch(e){msg=json;}
   var extId=window.__vgCurrentExt||'';
   var responded=false;
   function sendResponse(resp){if(responded)return;responded=true;
     try{if(toBackground)VidGrabExt.respondToPage(cbId,JSON.stringify(resp===undefined?null:resp));
     else VidGrabExt.respondToBackground(extId,cbId,JSON.stringify(resp===undefined?null:resp));}catch(e){}}
   var keep=false;
   (msgListeners[extId]||[]).slice().forEach(function(f){
     try{if(f(msg,{id:extId,url:location.href},sendResponse)===true)keep=true;}catch(e){}});
   if(!keep&&cbId>=0)setTimeout(function(){sendResponse(undefined);},0);
 };
 window.__vgFireInstalled=function(reason){
   installedListeners.forEach(function(f){try{f({reason:reason});}catch(e){}});};
 window.__vgFireAlarm=function(name){
   alarmListeners.forEach(function(f){try{f({name:name});}catch(e){}});};
 window.__vgStorageChanged=function(key,value){
   var extId=key.split(':')[0],k=key.substring(extId.length+1),changes={};
   var v=null;try{v=value===null?null:JSON.parse(value);}catch(e){v=value;}
   changes[k]={newValue:v};
   storageListeners.forEach(function(f){try{f(changes,'local');}catch(e){}});};
 function makeStorage(prefix){
   return {
     get:function(keys,cb){var out={};try{
       var list=Array.isArray(keys)?keys:(typeof keys==='string'?[keys]:Object.keys(keys||{}));
       if(keys===null||keys===undefined)list=[];
       list.forEach(function(k){var v=window.VidGrabExt?VidGrabExt.storageGet(prefix+k):null;
         if(v!==null&&v!==undefined){try{out[k]=JSON.parse(v);}catch(e){out[k]=v;}}
         else if(keys&&typeof keys==='object'&&!Array.isArray(keys))out[k]=keys[k];});
     }catch(e){}
     if(typeof cb==='function')setTimeout(function(){cb(out);},0);
     return Promise.resolve(out);},
     set:function(items,cb){try{Object.keys(items||{}).forEach(function(k){
       if(window.VidGrabExt)VidGrabExt.storageSet(prefix+k,JSON.stringify(items[k]));});}catch(e){}
     if(typeof cb==='function')setTimeout(cb,0); return Promise.resolve();},
     remove:function(keys,cb){try{(Array.isArray(keys)?keys:[keys]).forEach(function(k){
       if(window.VidGrabExt)VidGrabExt.storageRemove(prefix+k);});}catch(e){}
     if(typeof cb==='function')setTimeout(cb,0); return Promise.resolve();},
     clear:function(cb){if(typeof cb==='function')setTimeout(cb,0);return Promise.resolve();}
   };
 }
 window.__vgMakeChrome=function(extId){
   window.__vgCurrentExt=extId;
   var prefix=extId+':';
   var locales=null;
   function loadLocales(){if(locales!==null)return locales;locales={};
     try{['en','en_US','en_GB'].forEach(function(loc){
       if(Object.keys(locales).length)return;
       var text=window.VidGrabExt?VidGrabExt.readFile(extId,'_locales/'+loc+'/messages.json'):null;
       if(text)locales=JSON.parse(text);});}catch(e){}
     return locales;}
   return {
   runtime:{
     id:extId,
     getURL:function(p){return 'https://extension.vidgrab/'+extId+'/'+String(p||'').replace(/^\//,'');},
     getManifest:function(){try{var t=VidGrabExt.readFile(extId,'manifest.json');
       return t?JSON.parse(t):{};}catch(e){return {};}},
     sendMessage:function(){
       var args=[].slice.call(arguments),cb=null;
       if(typeof args[args.length-1]==='function')cb=args.pop();
       var msg=args.length>1?args[1]:args[0];
       if(cb){var id=cbSeq++;callbacks[id]=cb;
         try{VidGrabExt.sendMessage(extId,JSON.stringify(msg===undefined?null:msg),id);}
         catch(e){setTimeout(function(){cb(undefined);},0);}
         return undefined;}
       return new Promise(function(res){var pid=cbSeq++;callbacks[pid]=res;
         try{VidGrabExt.sendMessage(extId,JSON.stringify(msg===undefined?null:msg),pid);}
         catch(e){res(undefined);}});
     },
     onMessage:{addListener:function(f){(msgListeners[extId]=msgListeners[extId]||[]).push(f);},
       removeListener:function(f){var a=msgListeners[extId]||[];var i=a.indexOf(f);if(i>=0)a.splice(i,1);},
       hasListener:function(f){return (msgListeners[extId]||[]).indexOf(f)>=0;}},
     onInstalled:{addListener:function(f){installedListeners.push(f);}},
     onStartup:{addListener:function(){}},
     connect:function(){
       var portListeners=[];
       return {name:'',postMessage:function(m){
           try{VidGrabExt.sendMessage(extId,JSON.stringify(m),-1);}catch(e){}},
         disconnect:function(){},
         onMessage:{addListener:function(f){portListeners.push(f);}},
         onDisconnect:{addListener:function(){}}};}
   },
   storage:{
     local:makeStorage(prefix),sync:makeStorage(prefix+'sync:'),session:makeStorage(prefix+'session:'),
     onChanged:{addListener:function(f){storageListeners.push(f);}}
   },
   i18n:{getMessage:function(k,subs){var m=loadLocales()[k];
       var text=m&&m.message?m.message:k;
       if(subs){(Array.isArray(subs)?subs:[subs]).forEach(function(v,i){
         text=text.replace('$'+(i+1),v);});}
       return text;},
     getUILanguage:function(){return navigator.language;},
     getAcceptLanguages:function(cb){if(cb)cb([navigator.language]);}},
   alarms:{
     create:function(name,info){if(typeof name==='object'){info=name;name='';}
       info=info||{};var delay=info.delayInMinutes?info.delayInMinutes*60000:
         (info.when?Math.max(0,info.when-Date.now()):0);
       var period=info.periodInMinutes?info.periodInMinutes*60000:0;
       try{VidGrabExt.alarm(extId,name||'',delay,period);}catch(e){}},
     clear:function(name,cb){try{VidGrabExt.clearAlarm(extId,name||'');}catch(e){}
       if(cb)cb(true);return Promise.resolve(true);},
     onAlarm:{addListener:function(f){alarmListeners.push(f);}}
   },
   notifications:{
     create:function(id,options,cb){if(typeof id==='object'){options=id;id='';}
       try{VidGrabExt.notify(extId,(options&&options.title)||'',
         (options&&options.message)||'');}catch(e){}
       if(typeof cb==='function')cb(id||'');return Promise.resolve(id||'');},
     clear:function(id,cb){if(cb)cb(true);return Promise.resolve(true);}
   },
   declarativeNetRequest:{
     updateDynamicRules:function(options,cb){
       try{var current=JSON.parse(VidGrabExt.getDnr(extId)||'[]');
         var remove=(options&&options.removeRuleIds)||[];
         current=current.filter(function(r){return remove.indexOf(r.id)<0;});
         current=current.concat((options&&options.addRules)||[]);
         VidGrabExt.updateDnr(extId,JSON.stringify(current));}catch(e){}
       if(typeof cb==='function')setTimeout(cb,0);return Promise.resolve();},
     getDynamicRules:function(cb){var rules=[];
       try{rules=JSON.parse(VidGrabExt.getDnr(extId)||'[]');}catch(e){}
       if(typeof cb==='function')setTimeout(function(){cb(rules);},0);
       return Promise.resolve(rules);},
     updateSessionRules:function(options,cb){
       return this.updateDynamicRules(options,cb);}
   },
   webRequest:{
     onBeforeRequest:{addListener:function(fn,filter,extra){
       try{if(extra&&extra.indexOf('blocking')>=0&&filter&&filter.urls)
         VidGrabExt.registerWebRequest(extId,JSON.stringify(filter.urls));}catch(e){}},
       removeListener:function(){}},
     onHeadersReceived:{addListener:function(){},removeListener:function(){}},
     onCompleted:{addListener:function(){},removeListener:function(){}},
     onErrorOccurred:{addListener:function(){},removeListener:function(){}}
   },
   action:{setBadgeText:function(){},setBadgeBackgroundColor:function(){},
     onClicked:{addListener:function(){}}},
   browserAction:{setBadgeText:function(){},onClicked:{addListener:function(){}}},
   tabs:{query:function(q,cb){var t=[{id:1,url:location.href,title:document.title,active:true}];
       if(typeof cb==='function')setTimeout(function(){cb(t);},0);return Promise.resolve(t);},
     getCurrent:function(cb){var t={id:1,url:location.href};
       if(typeof cb==='function')setTimeout(function(){cb(t);},0);return Promise.resolve(t);}},
   extension:{getURL:function(p){return 'https://extension.vidgrab/'+extId+'/'+String(p||'').replace(/^\//,'');}}
   };
 };
 window.chrome=window.chrome&&window.chrome.runtime?window.chrome:window.__vgMakeChrome('vidgrab-extension');
 if(typeof window.browser==='undefined')window.browser=chrome;
 window.GM_getValue=function(k,d){try{var v=window.VidGrabExt?VidGrabExt.storageGet('gm:'+k):null;
   return v===null||v===undefined?d:JSON.parse(v);}catch(e){return d;}};
 window.GM_setValue=function(k,v){try{if(window.VidGrabExt)
   VidGrabExt.storageSet('gm:'+k,JSON.stringify(v));}catch(e){}};
 window.GM_deleteValue=function(k){try{if(window.VidGrabExt)
   VidGrabExt.storageRemove('gm:'+k);}catch(e){}};
 window.GM_addStyle=function(css){var s=document.createElement('style');s.textContent=css;
   (document.head||document.documentElement).appendChild(s);return s;};
 window.GM_xmlhttpRequest=function(o){try{
   fetch(o.url,{method:o.method||'GET',headers:o.headers||{},body:o.data})
     .then(function(r){return r.text().then(function(t){
       if(o.onload)o.onload({status:r.status,responseText:t,finalUrl:r.url});});})
     .catch(function(e){if(o.onerror)o.onerror(e);});
 }catch(e){if(o.onerror)o.onerror(e);}};
}catch(e){}})();
"""
}
