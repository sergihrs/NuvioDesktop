package com.nuvio.app.features.player.skip

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SkipIntervalResolveTest {
    private val outro = listOf(SkipInterval(startTime = 2303.0, endTime = 2406.0, type = "outro", provider = "introdb"))

    @Test
    fun `a quick answer is kept at once`() = runTest {
        var tries = 0
        assertEquals(outro, resolveSkipIntervals { tries++; delay(300); outro })
        assertEquals(1, tries)
        assertEquals(300L, currentTime)
    }

    @Test
    fun `an answer slower than the first try still arrives`() = runTest {
        // A connection busy with a torrent: the lookup takes longer than the first try allows.
        var tries = 0
        assertEquals(outro, resolveSkipIntervals { tries++; delay(4_500); outro })
        assertEquals(2, tries)
        assertEquals(4_000L + 4_500L, currentTime)
    }

    @Test
    fun `each try gets twice the time of the one before`() = runTest {
        val started = mutableListOf<Long>()
        assertEquals(outro, resolveSkipIntervals { started += currentTime; delay(9_000); outro })
        assertEquals(listOf(0L, 4_000L, 12_000L), started)
    }

    @Test
    fun `a lookup that never answers gives up`() = runTest {
        var tries = 0
        assertNull(resolveSkipIntervals { tries++; delay(Long.MAX_VALUE); outro })
        assertEquals(3, tries)
        assertEquals(4_000L + 8_000L + 16_000L, currentTime)
    }
}
