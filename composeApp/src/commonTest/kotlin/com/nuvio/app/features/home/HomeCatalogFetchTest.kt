package com.nuvio.app.features.home

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HomeCatalogFetchTest {
    @Test
    fun `a fast catalog is emitted before a slower one that started first`() = runTest {
        val delays = linkedMapOf("slow" to 300L, "fast" to 100L)

        val emitted = delays.keys.toList()
            .fetchAsCompleted(concurrency = 4) { key -> delay(delays.getValue(key)); key }
            .toList()

        assertEquals(listOf("fast", "slow"), emitted.map { (key, _) -> key })
    }

    @Test
    fun `no more than the allowed number of catalogs load at once`() = runTest {
        var inFlight = 0
        var maxInFlight = 0

        val emitted = (1..6).toList()
            .fetchAsCompleted(concurrency = 2) { index ->
                inFlight++
                maxInFlight = maxOf(maxInFlight, inFlight)
                delay(100L * index)
                inFlight--
                index
            }
            .toList()

        assertEquals(2, maxInFlight)
        assertEquals((1..6).toSet(), emitted.map { (index, _) -> index }.toSet())
    }

    @Test
    fun `a failing catalog does not hold back the others`() = runTest {
        val emitted = listOf("broken", "ok")
            .fetchAsCompleted(concurrency = 2) { key ->
                if (key == "broken") error("catalog failed")
                delay(50L)
                key
            }
            .toList()
            .toMap()

        assertTrue(emitted.getValue("broken").isFailure)
        assertEquals("ok", emitted.getValue("ok").getOrNull())
    }
}
