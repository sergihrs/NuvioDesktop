package com.nuvio.app.features.player.skip

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayerNextEpisodeRulesTest {
    // Skip data timed on a 2407 s web release: its outro runs from 38:21 to its end.
    private val webOutro = SkipInterval(startTime = 2_301.0, endTime = 2_407.0, type = "outro", provider = "introdb")

    @Test
    fun theOutroStartShowsTheCardWhenTheFileReachesIt() {
        assertFalse(cardAt(positionMs = 2_300_900, durationMs = 2_407_328))
        assertTrue(cardAt(positionMs = 2_301_000, durationMs = 2_407_328))
    }

    @Test
    fun anOutroStartingPastTheFilesEndLeavesTheCardToTheThreshold() {
        // A 2295.7 s Blu-ray of the same episode: the web outro starts after it ends; 99 % is at 2272.8 s.
        assertFalse(cardAt(positionMs = 2_272_000, durationMs = 2_295_752))
        assertTrue(cardAt(positionMs = 2_272_800, durationMs = 2_295_752))
    }

    @Test
    fun anOutroStartingInTheFilesLastTwoSecondsCountsAsPastIt() {
        // 1.5 s before the end: the threshold (99 % = 2279.5 s) decides. 2.5 s before: the outro start does.
        assertTrue(cardAt(positionMs = 2_280_000, durationMs = 2_302_500))
        assertFalse(cardAt(positionMs = 2_280_000, durationMs = 2_303_500))
    }

    @Test
    fun onlyOutrosStartingInsideTheFileAreKept() {
        val intro = SkipInterval(startTime = 30.0, endTime = 90.0, type = "intro", provider = "introdb")
        val earlyOutro = webOutro.copy(startTime = 2_200.0)

        assertEquals(listOf(earlyOutro), PlayerNextEpisodeRules.outrosWithin(listOf(intro, earlyOutro, webOutro), 2_295_752))
        // An unknown duration keeps them all.
        assertEquals(listOf(earlyOutro, webOutro), PlayerNextEpisodeRules.outrosWithin(listOf(intro, earlyOutro, webOutro), 0))
    }

    private fun cardAt(positionMs: Long, durationMs: Long) = PlayerNextEpisodeRules.shouldShowNextEpisodeCard(
        positionMs = positionMs,
        durationMs = durationMs,
        skipIntervals = listOf(webOutro),
        thresholdMode = NextEpisodeThresholdMode.PERCENTAGE,
        thresholdPercent = 99f,
        thresholdMinutesBeforeEnd = 2f,
    )
}
