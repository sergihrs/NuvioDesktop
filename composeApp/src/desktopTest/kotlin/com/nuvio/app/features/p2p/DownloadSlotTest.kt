package com.nuvio.app.features.p2p

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Every download starts undispatched on the test's single thread, so it holds or waits for the slot once started.
class DownloadSlotTest {
    private val closed = mutableListOf<String>()

    @Test
    fun downloadsRunOneAtATimeInTheOrderTheyAsked(): Unit = runBlocking {
        val slot = slot()
        val order = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        val downloads = listOf(
            start { slot.withSlot("a") { order += "a"; release.await() } },
            start { slot.withSlot("b") { order += "b" } },
            start { slot.withSlot("c") { order += "c" } },
        )
        assertEquals(listOf("a"), order)

        release.complete(Unit)
        downloads.forEach { it.await() }

        assertEquals(listOf("a", "b", "c"), order)
    }

    @Test
    fun theNextDownloadOfTheSameKeyTakesWhatTheOneBeforeLeft(): Unit = runBlocking {
        val slot = slot()
        val release = CompletableDeferred<Unit>()
        val first = start {
            slot.withSlot("pack") { turn ->
                release.await()
                assertTrue(turn.nextHasSameKey())
                turn.leave("engine")
            }
        }
        val second = start { slot.withSlot("pack") { turn -> turn.left } }

        release.complete(Unit)
        first.await()

        assertEquals("engine", second.await())
        assertTrue(closed.isEmpty())
    }

    @Test
    fun whatIsLeftIsClosedBeforeADownloadOfAnotherKeyRuns(): Unit = runBlocking {
        val slot = slot()
        slot.withSlot("pack") { turn -> turn.leave("engine") }

        val left = slot.withSlot("movie") { turn ->
            assertEquals(listOf("engine"), closed)
            turn.left
        }

        assertNull(left)
    }

    @Test
    fun nextHasSameKeyOnlyLooksAtTheDownloadThatGetsTheSlotNext(): Unit = runBlocking {
        val slot = slot()
        val release = CompletableDeferred<Unit>()
        val first = start {
            slot.withSlot("pack") { turn ->
                release.await()
                turn.nextHasSameKey()
            }
        }
        val others = listOf(
            start { slot.withSlot("movie") {} },
            start { slot.withSlot("pack") {} },
        )

        release.complete(Unit)
        others.forEach { it.await() }

        assertFalse(first.await())
    }

    @Test
    fun whatIsLeftIsClosedOnceTheDownloadItWasForIsCancelledAndNoneWaits(): Unit = runBlocking {
        val slot = slot()
        val release = CompletableDeferred<Unit>()
        val first = start {
            slot.withSlot("pack") { turn ->
                release.await()
                turn.leave("engine")
            }
        }
        val next = start { slot.withSlot("pack") { error("A cancelled download never runs") } }

        // Paused or deleted before it gets the slot.
        next.cancelAndJoin()
        release.complete(Unit)
        first.await()
        awaitChildren()

        assertEquals(listOf("engine"), closed)
    }

    @Test
    fun aCancelledDownloadLeavesWhatIsLeftToTheDownloadsStillWaiting(): Unit = runBlocking {
        val slot = slot()
        val release = CompletableDeferred<Unit>()
        val first = start {
            slot.withSlot("pack") { turn ->
                release.await()
                turn.leave("engine")
            }
        }
        val cancelled = start { slot.withSlot("pack") { error("A cancelled download never runs") } }
        val third = start { slot.withSlot("pack") { turn -> turn.left } }

        cancelled.cancelAndJoin()
        release.complete(Unit)
        first.await()
        awaitChildren()

        assertEquals("engine", third.await())
        assertTrue(closed.isEmpty())
    }

    private fun CoroutineScope.slot(): DownloadSlot<String> = DownloadSlot(this) { closed += it }

    private fun <T> CoroutineScope.start(block: suspend CoroutineScope.() -> T): Deferred<T> =
        async(start = CoroutineStart.UNDISPATCHED, block = block)

    // Also waits for the checks the slot launches when a waiting download is cancelled.
    private suspend fun CoroutineScope.awaitChildren() = coroutineContext.job.children.forEach { it.join() }
}
