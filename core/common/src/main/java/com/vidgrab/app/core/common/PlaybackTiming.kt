package com.vidgrab.app.core.common

import android.util.Log

/**
 * Phase 0 speed measurement (exact ms, on-device only): tap → extraction done →
 * player load → first frame → playing, plus rebuffer totals and which extraction
 * path won. Last [MAX] plays kept in memory; shown in Settings → About →
 * "Playback timings" and logged under tag [TAG]. Numbers only — no URL/title.
 */
object PlaybackTiming {
    private const val TAG = "VidGrabTiming"
    private const val MAX = 20

    data class Record(
        val network: String = "unknown", // wifi | mobile | unknown
        val path: String = "unknown", // cache | newpipe | ytdlp | extractor
        val extractionMs: Long = -1,
        val tapToLoadMs: Long = -1, // tap → player load() called
        val loadToFirstFrameMs: Long = -1,
        val tapToFirstFrameMs: Long = -1,
        val tapToPlayingMs: Long = -1,
        val rebufferCount: Int = 0,
        val rebufferMs: Long = 0,
        val height: Int = 0,
    ) {
        fun line(): String =
            "net=$network path=$path extract=${extractionMs}ms tap→load=${tapToLoadMs}ms " +
                "load→frame=${loadToFirstFrameMs}ms tap→frame=${tapToFirstFrameMs}ms " +
                "tap→playing=${tapToPlayingMs}ms rebuffer=${rebufferCount}x/${rebufferMs}ms h=$height"
    }

    private val records = ArrayDeque<Record>()
    private var tapAtMs = 0L
    private var loadAtMs = 0L
    private var current: Record? = null
    @Volatile var lastPath: String = "unknown"

    private fun now() = System.nanoTime() / 1_000_000

    @Synchronized
    fun begin(network: String) {
        tapAtMs = now(); loadAtMs = 0
        current = Record(network = network)
    }

    @Synchronized
    fun extractionDone(path: String, ms: Long) {
        // First extraction wins: a later recovery re-extract must not rewrite
        // the tap's own numbers (it produced phantom extract->load gaps).
        val c = current ?: return
        if (c.extractionMs >= 0) return
        current = c.copy(path = path, extractionMs = ms)
    }

    @Synchronized
    fun playerLoad() {
        // Only the load that follows this tap's extraction counts. Quality
        // step-downs, subtitle switches and recovery reloads call load()
        // again seconds later and used to overwrite tap->load, faking a
        // ~10s extract->load gap that never happened.
        val c = current ?: return
        if (tapAtMs == 0L || loadAtMs > 0 || c.extractionMs < 0) return
        loadAtMs = now()
        current = c.copy(tapToLoadMs = loadAtMs - tapAtMs)
    }

    @Synchronized
    fun firstFrame(height: Int) {
        val c = current ?: return
        if (loadAtMs == 0L || c.tapToFirstFrameMs >= 0) return
        val t = now()
        current = c.copy(
            loadToFirstFrameMs = if (loadAtMs > 0) t - loadAtMs else -1,
            tapToFirstFrameMs = if (tapAtMs > 0) t - tapAtMs else -1,
            height = height,
        )
        Log.i(TAG, current!!.line())
    }

    @Synchronized
    fun playing() {
        val c = current ?: return
        if (loadAtMs == 0L || c.tapToPlayingMs >= 0 || tapAtMs == 0L) return
        current = c.copy(tapToPlayingMs = now() - tapAtMs)
        finish()
    }

    @Synchronized
    fun rebuffer(count: Int, ms: Long) {
        current = current?.copy(rebufferCount = count, rebufferMs = ms)
        // Keep the stored copy fresh too if playing() already finished it.
        if (records.isNotEmpty() && current == null) {
            records[records.lastIndex] = records.last().copy(rebufferCount = count, rebufferMs = ms)
        }
    }

    @Synchronized
    private fun finish() {
        val c = current ?: return
        records.addLast(c)
        while (records.size > MAX) records.removeFirst()
        current = null
        Log.i(TAG, "done ${c.line()}")
        Log.i(TAG, "median tap→frame=${median { it.tapToFirstFrameMs }}ms extract=${median { it.extractionMs }}ms n=${records.size}")
    }

    @Synchronized
    fun snapshot(): List<Record> = records.toList().reversed()

    @Synchronized
    fun clear() { records.clear(); current = null; tapAtMs = 0 }

    fun median(values: List<Long>): Long {
        val v = values.filter { it >= 0 }.sorted()
        return if (v.isEmpty()) -1 else v[v.size / 2]
    }

    @Synchronized
    fun median(selector: (Record) -> Long): Long = median(records.map(selector))
}
