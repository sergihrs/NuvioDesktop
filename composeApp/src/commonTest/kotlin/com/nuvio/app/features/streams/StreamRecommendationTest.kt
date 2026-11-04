package com.nuvio.app.features.streams

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StreamRecommendationTest {
    // At 50 minutes, a 1080p H.264 encode breaks up below 0.6 GB and is about a remux above 7 GB; HEVC needs 1.6x less.
    private val runtimeMinutes = 50

    private val popularH264 = torrent("Movie.2024.1080p.WEB-DL.H.264-AAA", seeders = 400, gigabytes = 3.0)
    private val popularHevc = torrent("Movie.2024.1080p.WEB-DL.x265-BBB", seeders = 250, gigabytes = 1.6)
    private val smallHevc = torrent("Movie.2024.1080p.WEB-DL.x265-CCC", seeders = 300, gigabytes = 1.0)
    private val thinHevc = torrent("Movie.2024.1080p.WEB-DL.x265-DDD", seeders = 40, gigabytes = 1.4)
    private val starved = torrent("Movie.2024.1080p.WEB-DL.x264-EEE", seeders = 1000, gigabytes = 0.5)

    @Test
    fun recommendsTheSmallestWellSeededEncodeThatIsNotStarved() {
        val streams = listOf(starved, popularH264, smallHevc, thinHevc, popularHevc)

        val recommendation = recommendStreams(streams, runtimeMinutes)

        assertEquals(setOf(smallHevc), recommendation.recommended)
        assertEquals(listOf(smallHevc, starved, popularH264, thinHevc, popularHevc), recommendation.streams)
    }

    @Test
    fun aLeanReEncodeWithAFarBiggerSwarmBeatsABiggerWebDl() {
        val webDl = torrent("Show.S01E01.1080p.AMZN.WEB-DL.DDP5.1.H265-NNN", seeders = 96, gigabytes = 1.67)
        val reEncode = torrent("Show.S01E01.1080p.WEBRip.10bit.x265-OOO", seeders = 647, gigabytes = 0.48)

        val recommendation = recommendStreams(listOf(webDl, reEncode), runtimeMinutes = 45)

        assertEquals(setOf(reEncode), recommendation.recommended)
    }

    @Test
    fun aResolutionWhoseTorrentsHaveFarFewerSeedersThanTheListGetsNoRecommendation() {
        val thin4k = torrent("Movie.2024.2160p.WEB-DL.x265-FFF", seeders = 10, gigabytes = 5.0)

        val streams = listOf(thin4k, starved, popularH264, smallHevc, popularHevc)

        val recommendation = recommendStreams(streams, runtimeMinutes)

        assertEquals(setOf(smallHevc), recommendation.recommended)
    }

    @Test
    fun aListOfThinSwarmsStillGetsItsBetterSeededHalfRecommended() {
        val best = torrent("Movie.2024.1080p.BluRay.x264-GGG", seeders = 3, gigabytes = 3.0)
        val second = torrent("Movie.2024.1080p.BluRay.x265-HHH", seeders = 2, gigabytes = 1.6)
        val single = torrent("Movie.2024.1080p.BluRay.x264-III", seeders = 1, gigabytes = 2.5)

        val recommendation = recommendStreams(listOf(best, second, single), runtimeMinutes)

        assertEquals(setOf(second), recommendation.recommended)
    }

    @Test
    fun eachResolutionsPickMovesToTheTopOfItsOwnStreams() {
        val big4k = torrent("Movie.2024.2160p.WEB-DL.H.264-JJJ", seeders = 300, gigabytes = 9.0)
        val small4k = torrent("Movie.2024.2160p.WEB-DL.H.265-KKK", seeders = 200, gigabytes = 4.5)

        val recommendation = recommendStreams(listOf(big4k, small4k, popularH264, popularHevc), runtimeMinutes)

        assertEquals(setOf(small4k, popularHevc), recommendation.recommended)
        assertEquals(listOf(small4k, big4k, popularHevc, popularH264), recommendation.streams)
    }

    @Test
    fun upscalesAndCameraCopiesAreNeverRecommended() {
        val upscale = torrent("Movie.2024.1080p.AI.Upscale.x265-LLL", seeders = 900, gigabytes = 1.5)
        val camera = torrent("Movie.2024.1080p.HDCAM.x265-MMM", seeders = 800, gigabytes = 1.5)

        val recommendation = recommendStreams(listOf(upscale, camera, popularH264), runtimeMinutes)

        assertEquals(setOf(popularH264), recommendation.recommended)
    }

    @Test
    fun onlyStreamsTheCallerAcceptsAreRecommended() {
        val streams = listOf(popularH264, popularHevc)

        val recommendation = recommendStreams(streams, runtimeMinutes) { it == popularH264 }

        assertEquals(setOf(popularH264), recommendation.recommended)
    }

    @Test
    fun nothingIsRecommendedWithoutTheRuntimeOrSeeders() {
        val streams = listOf(popularH264, popularHevc)
        val direct = StreamItem(
            name = "Addon\n1080p",
            title = "Movie 1080p",
            url = "https://example.com/a.mkv",
            addonName = "Addon",
            addonId = "addon:a",
        )

        assertEquals(StreamRecommendation(streams, emptySet()), recommendStreams(streams, runtimeMinutes = null))
        assertTrue(recommendStreams(listOf(direct), runtimeMinutes).recommended.isEmpty())
    }

    private fun torrent(release: String, seeders: Int, gigabytes: Double): StreamItem = StreamItem(
        name = "Torrentio\n${if ("2160p" in release) "4k" else "1080p"}",
        title = "$release\n👤 $seeders 💾 $gigabytes GB ⚙️ Tracker",
        infoHash = release.hashCode().toUInt().toString(16).padStart(40, '0'),
        addonName = "Torrentio",
        addonId = "addon:torrentio",
        behaviorHints = StreamBehaviorHints(filename = "$release.mkv"),
    )
}
