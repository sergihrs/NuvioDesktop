package com.nuvio.app.core.network

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class NetworkConditionTest {
    private val servers = listOf("https://primary/rest/v1/", "https://fallback/rest/v1/")

    @Test
    fun `no internet wins without probing servers`() = runBlocking {
        val probed = mutableListOf<String>()
        val condition = resolveNetworkCondition(
            probeInternet = { false },
            serverUrls = servers,
            probeServer = { url -> probed += url; true },
        )
        assertEquals(NetworkCondition.NoInternet, condition)
        assertTrue(probed.isEmpty())
    }

    @Test
    fun `configured servers that all fail are unreachable`() = runBlocking {
        val condition = resolveNetworkCondition(
            probeInternet = { true },
            serverUrls = servers,
            probeServer = { false },
        )
        assertEquals(NetworkCondition.ServersUnreachable, condition)
    }

    @Test
    fun `one answering server is enough`() = runBlocking {
        val condition = resolveNetworkCondition(
            probeInternet = { true },
            serverUrls = servers,
            probeServer = { url -> url == servers.last() },
        )
        assertEquals(NetworkCondition.Online, condition)
    }

    @Test
    fun `a build without servers is online once the internet answers`() = runBlocking {
        val condition = resolveNetworkCondition(
            probeInternet = { true },
            serverUrls = emptyList(),
            probeServer = { error("no server to probe") },
        )
        assertEquals(NetworkCondition.Online, condition)
    }

    @Test
    fun `no network link shows no internet at once`() {
        assertEquals(NetworkCondition.NoInternet, conditionWhileProbing(NetworkCondition.Unknown, linkDown = true))
        assertEquals(NetworkCondition.NoInternet, conditionWhileProbing(NetworkCondition.Online, linkDown = true))
    }

    @Test
    fun `with a link the condition waits for the probes`() {
        assertEquals(NetworkCondition.Checking, conditionWhileProbing(NetworkCondition.Unknown, linkDown = false))
        assertEquals(NetworkCondition.Online, conditionWhileProbing(NetworkCondition.Online, linkDown = false))
        assertEquals(NetworkCondition.NoInternet, conditionWhileProbing(NetworkCondition.NoInternet, linkDown = false))
    }

    @Test
    fun `an answering probe does not wait for one that hangs`() = runTest {
        var hangingProbeCancelled = false
        val answered = listOf("hangs", "answers").anyAnswers { probe ->
            if (probe == "hangs") {
                try {
                    awaitCancellation()
                } finally {
                    hangingProbeCancelled = true
                }
            } else {
                true
            }
        }
        assertTrue(answered)
        assertTrue(hangingProbeCancelled)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `no answer when every probe fails`() = runTest {
        assertFalse(listOf(1, 2).anyAnswers { false })
        assertFalse(emptyList<Int>().anyAnswers { true })
    }

    @Test
    fun `a probe that ignores cancellation still gives up at the timeout`() = runTest {
        val answered = backgroundScope.answersWithin(timeoutMs = 4_500) {
            withContext(NonCancellable) { delay(60_000) }
            true
        }
        assertFalse(answered)
        assertEquals(4_500L, currentTime)
    }

    @Test
    fun `a probe answers within the timeout or fails`() = runTest {
        assertTrue(backgroundScope.answersWithin(timeoutMs = 4_500) { true })
        assertFalse(backgroundScope.answersWithin(timeoutMs = 4_500) { error("connection refused") })
    }
}
