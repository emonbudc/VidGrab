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
    /** True when the package declares a background page/service worker (not run). */
    val hasBackground: Boolean = false,
    val contentScripts: List<ContentScript> = emptyList(),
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
    private fun metaFile(): File = File(root(), "installed.json")

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        _list.value = loadMeta()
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

    // WebExtension match pattern (scheme://host/path with wildcards) against a page URL.
    fun matchesPattern(pattern: String, url: String): Boolean {
        if (pattern == "<all_urls>") return url.startsWith("http")
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path.orEmpty().ifBlank { "/" }
        val m = Regex("""^(\*|https?|file|ftp)://([^/]*)(/.*)?$""").matchEntire(pattern.trim())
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
        val regex = glob.split('*').joinToString(".*") { Regex.escape(it) }
        return Regex("^$regex$", RegexOption.DOT_MATCHES_ALL).matches(value)
    }

    /**
     * The JS to evaluate in [url]'s page: chrome.* shim + every enabled
     * extension's matching content scripts and CSS. Null when nothing applies.
     */
    fun injectionScript(url: String): String? {
        val enabled = _list.value.filter { it.enabled }
        if (enabled.isEmpty() || !url.startsWith("http")) return null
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
 var listeners=[];
 window.__vgMakeChrome=function(extId){
   var prefix=extId+':';
   return {
   runtime:{
     id:extId,
     getURL:function(p){return p;},
     getManifest:function(){return {};},
     sendMessage:function(){var cb=arguments[arguments.length-1];
       if(typeof cb==='function')setTimeout(function(){cb(undefined);},0);},
     onMessage:{addListener:function(f){listeners.push(f);},removeListener:function(){}},
     connect:function(){return {postMessage:function(){},disconnect:function(){},
       onMessage:{addListener:function(){}},onDisconnect:{addListener:function(){}}};}
   },
   storage:{local:{
     get:function(keys,cb){var out={};try{
       var list=Array.isArray(keys)?keys:(typeof keys==='string'?[keys]:Object.keys(keys||{}));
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
     if(typeof cb==='function')setTimeout(cb,0); return Promise.resolve();}
   }},
   i18n:{getMessage:function(k){return k;},getUILanguage:function(){return navigator.language;}},
   extension:{getURL:function(p){return p;}}
   };
 };
 window.chrome=window.chrome||window.__vgMakeChrome('vidgrab-extension');
 if(typeof window.browser==='undefined')window.browser=chrome;
 // Userscript GM_* basics.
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
