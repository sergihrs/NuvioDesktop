package com.nuvio.app.features.player

import com.nuvio.app.features.player.skip.NextEpisodeThresholdMode
import com.nuvio.app.features.player.skip.PlayerNextEpisodeRules
import com.nuvio.app.features.player.skip.SkipInterval
import com.nuvio.app.features.player.skip.internalSkipAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The next-episode card on the merged list: the file's own credits chapter, else the skip data, else the threshold. */
class NextEpisodeCardChaptersTest {
    // Arcane S2E3, a 1080p web release (2406.709 s) with its own chapters, and IntroDB's answer for the episode.
    private val durationMs = 2_406_709L
    private val story = listOf(
        PlayerChapter(0L, "Part 01"),
        PlayerChapter(152_500L, "Intro"),
        PlayerChapter(216_500L, "Part 02"),
    )
    private val credits = PlayerChapter(2_209_450L, "Credits")
    private val introDb = listOf(
        SkipInterval(startTime = 148.2, endTime = 211.5, type = "intro", provider = "introdb"),
        SkipInterval(startTime = 2_303.0, endTime = 2_406.0, type = "outro", provider = "introdb"),
    )

    @Test
    fun theFilesCreditsChapterStartsTheCardBeforeTheSkipDatasOutro() {
        val merged = merged(introDb, story + credits)

        assertFalse(cardAt(2_209_400, merged))
        assertTrue(cardAt(2_209_450, merged))
    }

    @Test
    fun aCreditsChapterLaterThanTheSkipDatasOutroWins() {
        val merged = merged(listOf(introDb[1].copy(startTime = 2_159.5)), story + credits)

        assertFalse(cardAt(2_200_000, merged))
        assertTrue(cardAt(2_209_450, merged))
    }

    @Test
    fun withoutACreditsChapterTheSkipDataDecides() {
        val merged = merged(introDb, story)

        assertFalse(cardAt(2_302_900, merged))
        assertTrue(cardAt(2_303_000, merged))
    }

    @Test
    fun aCreditsChapterAloneStartsTheCard() {
        val merged = merged(emptyList(), story + credits)

        assertFalse(cardAt(2_209_400, merged))
        assertTrue(cardAt(2_209_450, merged))
    }

    @Test
    fun withNeitherTheThresholdDecides() {
        // 99 % of the file: 2382.642 s.
        assertFalse(cardAt(2_382_600, merged(emptyList(), story)))
        assertTrue(cardAt(2_382_642, merged(emptyList(), story)))
    }

    @Test
    fun aPostCreditsChapterKeepsTheCardAwayUntilItHasPlayed() {
        val merged = merged(introDb, story + credits + PlayerChapter(2_380_000L, "Post-Credits Scene"))

        assertFalse(cardAt(2_300_000, merged))
        assertFalse(cardAt(2_400_000, merged))
        assertTrue(cardAt(durationMs, merged))
        // Skip Outro goes to the scene.
        val outro = merged.single { it.type == "outro" }
        assertEquals(2_380_000L, outro.internalSkipAction(merged, durationMs)?.targetMs)
        assertEquals(true, outro.internalSkipAction(merged, durationMs)?.skipsToPostCredits)
    }

    @Test
    fun aStoryChapterAfterTheCreditsLeavesTheCardToTheThreshold() {
        val merged = merged(introDb, story + credits + PlayerChapter(2_350_000L, "Part 03"))

        assertFalse(cardAt(2_349_000, merged))
        assertFalse(cardAt(2_382_600, merged))
        assertTrue(cardAt(2_382_642, merged))
    }

    @Test
    fun aCreditsChapterOverFourMinutesIsLeftToTheSkipData() {
        val merged = merged(introDb, story + PlayerChapter(2_160_000L, "Credits"))

        assertFalse(cardAt(2_200_000, merged))
        assertTrue(cardAt(2_303_000, merged))
    }

    private fun merged(api: List<SkipInterval>, chapters: List<PlayerChapter>) =
        mergeSkipIntervals(api, ChapterSkipIntervals.fromChapters(chapters, durationMs))

    private fun cardAt(positionMs: Long, intervals: List<SkipInterval>) = PlayerNextEpisodeRules.shouldShowNextEpisodeCard(
        positionMs = positionMs,
        durationMs = durationMs,
        skipIntervals = intervals,
        thresholdMode = NextEpisodeThresholdMode.PERCENTAGE,
        thresholdPercent = 99f,
        thresholdMinutesBeforeEnd = 2f,
    )
}
