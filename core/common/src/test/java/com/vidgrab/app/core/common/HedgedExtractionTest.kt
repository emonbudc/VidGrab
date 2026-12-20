package com.vidgrab.app.core.common

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class HedgedExtractionTest {

    @Test
    fun `fast primary wins and secondary never starts`() = runBlocking {
        val secondaryStarted = AtomicBoolean(false)
        val result = hedgedRace(
            primary = { delay(50); "primary" },
            secondary = { secondaryStarted.set(true); "secondary" },
            hedgeDelayMs = 800,
            isPlayable = { true },
        )
        assertEquals("primary", result.value)
        assertEquals(ExtractionPath.PRIMARY, result.winner)
        assertFalse(result.hedged)
        assertFalse(secondaryStarted.get())
    }

    @Test
    fun `slow primary is hedged and faster secondary wins and cancels primary`() = runBlocking {
        val primaryCancelled = AtomicBoolean(false)
        val result = hedgedRace(
            primary = {
                try {
                    delay(5_000); "primary"
                } catch (cancelled: CancellationException) {
                    primaryCancelled.set(true)
                    throw cancelled
                }
            },
            secondary = { delay(50); "secondary" },
            hedgeDelayMs = 100,
            isPlayable = { true },
        )
        assertEquals("secondary", result.value)
        assertEquals(ExtractionPath.SECONDARY, result.winner)
        assertTrue(result.hedged)
        // The loser runs detached now; cancellation lands asynchronously.
        val deadline = System.currentTimeMillis() + 2_000
        while (!primaryCancelled.get() && System.currentTimeMillis() < deadline) delay(25)
        assertTrue(primaryCancelled.get())
    }

    @Test
    fun `primary failure starts secondary immediately without waiting for hedge`() = runBlocking {
        val startedAt = System.currentTimeMillis()
        val result = hedgedRace(
            primary = { throw IllegalStateException("HTTP 403") },
            secondary = { "secondary" },
            hedgeDelayMs = 10_000,
            isPlayable = { true },
        )
        assertEquals("secondary", result.value)
        assertTrue(System.currentTimeMillis() - startedAt < 2_000)
    }

    @Test
    fun `unplayable primary result does not win over playable secondary`() = runBlocking {
        val result = hedgedRace(
            primary = { "empty" },
            secondary = { delay(20); "playable" },
            hedgeDelayMs = 10_000,
            isPlayable = { it == "playable" },
        )
        assertEquals("playable", result.value)
        assertEquals(ExtractionPath.SECONDARY, result.winner)
    }

    @Test
    fun `preferred secondary leads and fast win does not start primary`() = runBlocking {
        val primaryStarted = AtomicBoolean(false)
        val result = hedgedRace(
            primary = { primaryStarted.set(true); "primary" },
            secondary = { delay(30); "secondary" },
            hedgeDelayMs = 800,
            preferred = ExtractionPath.SECONDARY,
            isPlayable = { true },
        )
        assertEquals(ExtractionPath.SECONDARY, result.winner)
        assertFalse(primaryStarted.get())
    }

    @Test
    fun `both failing throws the first failure`() = runBlocking {
        try {
            hedgedRace<String>(
                primary = { throw IllegalStateException("primary down") },
                secondary = { throw IllegalStateException("secondary down") },
                hedgeDelayMs = 10_000,
                isPlayable = { true },
            )
            fail("expected failure")
        } catch (error: IllegalStateException) {
            assertEquals("primary down", error.message)
        }
    }

    @Test
    fun `winner returns immediately even when loser ignores cancellation`() = runBlocking {
        // v1.3.5 regression: extractors block on IO/process work that ignores
        // cancellation. The race must not join the loser before returning.
        val startedAt = System.currentTimeMillis()
        val result = hedgedRace(
            primary = {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    Thread.sleep(10_000); "primary"
                }
            },
            secondary = { delay(50); "secondary" },
            hedgeDelayMs = 100,
            isPlayable = { true },
        )
        assertEquals("secondary", result.value)
        assertTrue(
            "winner waited on non-cancellable loser",
            System.currentTimeMillis() - startedAt < 3_000,
        )
    }

    @Test
    fun `race times out instead of loading forever`() = runBlocking {
        val startedAt = System.currentTimeMillis()
        try {
            hedgedRace(
                primary = { delay(60_000); "primary" },
                secondary = { delay(60_000); "secondary" },
                hedgeDelayMs = 100,
                timeoutMs = 500,
                isPlayable = { true },
            )
            fail("expected timeout failure")
        } catch (error: IllegalStateException) {
            assertTrue(error.message!!.contains("timed out"))
            assertTrue(System.currentTimeMillis() - startedAt < 3_000)
        }
    }

    @Test
    fun `loading stages hide short stalls`() {
        // First load: thumbnail only for 600ms.
        assertEquals(BufferStage.NONE, LoadingStages.stage(0, firstLoad = true))
        assertEquals(BufferStage.NONE, LoadingStages.stage(599, firstLoad = true))
        assertEquals(BufferStage.SPINNER, LoadingStages.stage(600, firstLoad = true))
        // Rebuffer: quiet, then line hint, then spinner.
        assertEquals(BufferStage.NONE, LoadingStages.stage(799, firstLoad = false))
        assertEquals(BufferStage.LINE_HINT, LoadingStages.stage(800, firstLoad = false))
        assertEquals(BufferStage.LINE_HINT, LoadingStages.stage(1_999, firstLoad = false))
        assertEquals(BufferStage.SPINNER, LoadingStages.stage(2_000, firstLoad = false))
    }
}
