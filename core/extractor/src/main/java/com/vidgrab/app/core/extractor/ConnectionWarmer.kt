package com.vidgrab.app.core.extractor

import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * DNS/connection warm-up (Phase 3 speed work): on app start, pay the DNS + TCP +
 * TLS cost for the hosts extraction and playback are about to use, so the first
 * tap does not. Requests go through the shared [OkHttpClient], so the warmed
 * connections sit in the same pool the extractor uses — and the player's client
 * is derived from it, sharing that pool for the first segment too.
 *
 * Best-effort and fire-and-forget: failures are silent, nothing blocks startup,
 * and the caller gates on the user's prefetch setting so mobile data is not
 * spent unasked. Stream hosts (`*.googlevideo.com`) are per-video shards, so
 * only their DNS is warmed; the reusable TLS connections are YouTube's and the
 * thumbnail CDN's.
 */
class ConnectionWarmer(private val client: OkHttpClient) {

    /** Warms DNS for stream hosts. Blocking — call off the main thread. */
    fun warmDns() {
        for (host in DNS_HOSTS) {
            runCatching { client.dns.lookup(host) }
        }
    }

    /** Opens pooled TLS connections to the main hosts with tiny HEAD requests. */
    fun warmConnections() {
        for (url in CONNECT_URLS) {
            val request = Request.Builder().url(url).head().build()
            client.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = Unit
                override fun onResponse(call: Call, response: Response) {
                    response.close()
                }
            })
        }
    }

    private companion object {
        val CONNECT_URLS = listOf(
            "https://www.youtube.com/",
            "https://i.ytimg.com/",
        )
        val DNS_HOSTS = listOf(
            "www.youtube.com",
            "i.ytimg.com",
            "redirector.googlevideo.com",
        )
    }
}
