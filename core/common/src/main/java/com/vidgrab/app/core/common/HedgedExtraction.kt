package com.vidgrab.app.core.common

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
 * a playable value wins and the other is cancelled, so a normal fast play costs
 * exactly one request and a slow or refused (HTTP 403) one gets a parallel
 * second chance instead of a serial wait.
 *
 * [preferred] names the path to start first — the caller remembers the last
 * winner and passes it back, so a path that keeps winning keeps leading.
 */
suspend fun <T> hedgedRace(
    primary: suspend () -> T,
    secondary: suspend () -> T,
    hedgeDelayMs: Long = 800,
    preferred: ExtractionPath = ExtractionPath.PRIMARY,
    isPlayable: (T) -> Boolean,
): HedgedResult<T> = coroutineScope {
    val firstPath = preferred
    val secondPath =
        if (preferred == ExtractionPath.PRIMARY) ExtractionPath.SECONDARY else ExtractionPath.PRIMARY
    val firstCall = if (preferred == ExtractionPath.PRIMARY) primary else secondary
    val secondCall = if (preferred == ExtractionPath.PRIMARY) secondary else primary

    val outcomes = Channel<Outcome<T>>(Channel.UNLIMITED)
    fun CoroutineScope.start(path: ExtractionPath, call: suspend () -> T) = async {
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

    val first = start(firstPath, firstCall)
    var second: kotlinx.coroutines.Deferred<Outcome<T>>? = null
    var hedged = false
    fun startSecond() {
        if (second == null) {
            hedged = true
            second = start(secondPath, secondCall)
        }
    }
    // The hedge timer: second path joins only if the first is still working.
    val timer = launch {
        delay(hedgeDelayMs)
        if (!first.isCompleted) startSecond()
    }

    var firstFailure: Throwable? = null
    var unplayableFallback: HedgedResult<T>? = null
    var remaining = 2
    try {
        while (remaining > 0) {
            when (val outcome = outcomes.receive()) {
                is Outcome.Playable -> {
                    timer.cancel()
                    first.cancel()
                    second?.cancel()
                    return@coroutineScope HedgedResult(outcome.value, outcome.path, hedged)
                }
                is Outcome.Unplayable -> {
                    // A result without a playable stream is not a win; keep it only
                    // as a last resort and let the other path try.
                    if (unplayableFallback == null) {
                        unplayableFallback = HedgedResult(outcome.value, outcome.path, hedged)
                    }
                    if (outcome.path == firstPath) startSecond()
                    remaining--
                    if (second == null) break
                }
                is Outcome.Failed -> {
                    if (firstFailure == null) firstFailure = outcome.error
                    if (outcome.path == firstPath) startSecond()
                    remaining--
                    if (second == null) break
                }
            }
            // Both paths reported without a playable result.
            if (second != null && first.isCompleted && second!!.isCompleted) break
        }
    } finally {
        timer.cancel()
    }
    unplayableFallback?.let { return@coroutineScope it.copy(hedged = hedged) }
    throw firstFailure ?: IllegalStateException("Extraction produced no playable stream")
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
