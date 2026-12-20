package com.vidgrab.app.core.common

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Which extraction path produced a playable result. */
enum class ExtractionPath { PRIMARY, SECONDARY }

data class HedgedResult<T>(
    val value: T,
    val winner: ExtractionPath,
    /** True when the second path was actually started (slow or failed first path). */
    val hedged: Boolean,
)

/**
 * Hedged parallel extraction: the fast path starts alone; the second path only
 * joins when the first has not produced a playable result within [hedgeDelayMs],
 * or when it fails / returns something unplayable. Whichever path first yields
 * a playable value wins.
 *
 * CRITICAL (v1.3.5 regression): attempts run in a DETACHED supervisor scope and
 * the winner returns immediately, without joining the loser. Both extractors
 * do blocking, non-cancellable work (NewPipe network IO, yt-dlp process
 * execution): cancelling them does not stop the thread. The previous
 * coroutineScope version waited for the cancelled loser to actually finish
 * before returning the winner, so with an 800ms hedge delay yt-dlp started on
 * nearly every play and playback waited on it for tens of seconds — infinite
 * loading with no error. The loser's late result is simply discarded.
 *
 * [timeoutMs] bounds the whole race: if neither path produces a result in
 * time, this throws instead of loading forever.
 */
suspend fun <T> hedgedRace(
    primary: suspend () -> T,
    secondary: suspend () -> T,
    hedgeDelayMs: Long = 4_000,
    preferred: ExtractionPath = ExtractionPath.PRIMARY,
    timeoutMs: Long = 30_000,
    isPlayable: (T) -> Boolean,
): HedgedResult<T> {
    val firstPath = preferred
    val secondPath =
        if (preferred == ExtractionPath.PRIMARY) ExtractionPath.SECONDARY else ExtractionPath.PRIMARY
    val firstCall = if (preferred == ExtractionPath.PRIMARY) primary else secondary
    val secondCall = if (preferred == ExtractionPath.PRIMARY) secondary else primary

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // Caller cancellation (newer tap, leaving the page) stops the race too.
    val parentJob = currentCoroutineContext().job
    val parentHook = parentJob.invokeOnCompletion { cause ->
        if (cause is CancellationException) scope.coroutineContext.job.cancel()
    }

    val outcomes = Channel<Outcome<T>>(Channel.UNLIMITED)
    fun start(path: ExtractionPath, call: suspend () -> T) = scope.async {
        val outcome = try {
            val value = call()
            if (isPlayable(value)) Outcome.Playable(path, value) else Outcome.Unplayable(path, value)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            Outcome.Failed(path, error)
        }
        outcomes.trySend(outcome)
        outcome
    }

    val lock = Any()
    val first = start(firstPath, firstCall)
    var second: kotlinx.coroutines.Deferred<Outcome<T>>? = null
    var hedged = false
    fun startSecond() {
        synchronized(lock) {
            if (second == null) {
                hedged = true
                second = start(secondPath, secondCall)
            }
        }
    }
    val timer = scope.launch {
        delay(hedgeDelayMs)
        if (!first.isCompleted) startSecond()
    }

    var firstFailure: Throwable? = null
    var unplayableFallback: HedgedResult<T>? = null
    try {
        val result = withTimeoutOrNull(timeoutMs) {
            var remaining = 2
            while (remaining > 0) {
                when (val outcome = outcomes.receive()) {
                    is Outcome.Playable -> return@withTimeoutOrNull HedgedResult(
                        outcome.value, outcome.path, synchronized(lock) { hedged },
                    )
                    is Outcome.Unplayable -> {
                        if (unplayableFallback == null) {
                            unplayableFallback = HedgedResult(
                                outcome.value, outcome.path, synchronized(lock) { hedged },
                            )
                        }
                        if (outcome.path == firstPath) startSecond()
                        remaining--
                    }
                    is Outcome.Failed -> {
                        if (firstFailure == null) firstFailure = outcome.error
                        if (outcome.path == firstPath) startSecond()
                        remaining--
                    }
                }
                // Only received outcomes end the race. Checking isCompleted
                // here raced: the second path could finish (outcome queued
                // but unread) and the loop broke, throwing the first failure.
            }
            null
        }
        currentCoroutineContext().ensureActive()
        if (result != null) return result
        unplayableFallback?.let { return it.copy(hedged = synchronized(lock) { hedged }) }
        throw firstFailure
            ?: IllegalStateException("Extraction timed out. Tap to retry.")
    } finally {
        // Cancel, never join: blocking extractor work may ignore cancellation
        // for a long time and must not hold playback hostage.
        timer.cancel()
        first.cancel()
        synchronized(lock) { second }?.cancel()
        parentHook.dispose()
    }
}

private sealed interface Outcome<T> {
    val path: ExtractionPath
    data class Playable<T>(override val path: ExtractionPath, val value: T) : Outcome<T>
    data class Unplayable<T>(override val path: ExtractionPath, val value: T) : Outcome<T>
    data class Failed<T>(override val path: ExtractionPath, val error: Throwable) : Outcome<T>
}

/** How much loading feedback a stall has earned; buffer stays invisible first. */
enum class BufferStage { NONE, LINE_HINT, SPINNER }

object LoadingStages {
    const val FIRST_LOAD_SPINNER_MS = 600L
    const val REBUFFER_QUIET_MS = 800L
    const val REBUFFER_SPINNER_MS = 2_000L
    const val SPINNER_MIN_VISIBLE_MS = 400L

    /**
     * First load: nothing for [FIRST_LOAD_SPINNER_MS] (thumbnail carries it),
     * then a small spinner. Rebuffer mid-playback: nothing for
     * [REBUFFER_QUIET_MS], then only a progress-line hint, and a spinner only
     * once the stall is long enough that hiding it would feel broken.
     */
    fun stage(elapsedMs: Long, firstLoad: Boolean): BufferStage = when {
        firstLoad -> if (elapsedMs >= FIRST_LOAD_SPINNER_MS) BufferStage.SPINNER else BufferStage.NONE
        elapsedMs >= REBUFFER_SPINNER_MS -> BufferStage.SPINNER
        elapsedMs >= REBUFFER_QUIET_MS -> BufferStage.LINE_HINT
        else -> BufferStage.NONE
    }
}
