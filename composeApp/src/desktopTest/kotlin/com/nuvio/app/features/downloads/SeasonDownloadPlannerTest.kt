package com.nuvio.app.features.downloads

import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The planner on real addon answers for every episode of a ten-episode season (fixtures trimmed to 30 streams). */
class SeasonDownloadPlannerTest {
    private val streams: Map<Int, List<StreamItem>> = (1..10).associateWith { fixture("severance-s2e%02d".format(it)) }
    private val season = (1..10).map { SeasonEpisode(season = 2, episode = it, isReleased = true, isDownloaded = false) }
    private val planner = SeasonDownloadPlanner(season)

    @Test
    fun aSeasonPackGivesEveryEpisodeItsFileOfTheSameTorrent() {
        val pack = stream(1, infoHash = "6505d025")

        val plan = planner.plan(pack, pickedEpisode = 1, streamsByEpisode = streams)

        assertEquals(10, planner.coverage(pack, pickedEpisode = 1, streamsByEpisode = streams))
        plan.drop(1).forEach { episodePlan ->
            val download = assertIs<EpisodePlan.Download>(episodePlan)
            assertEquals(EpisodeMatch.SamePack, download.match)
            assertEquals(pack.infoHash, download.stream.infoHash)
            assertEquals(download.episode.episode, download.stream.fileIdx)
        }
    }

    @Test
    fun aSingleEpisodeReleaseFollowsItsBingeGroupToTheNextFileName() {
        val release = stream(1, infoHash = "a0d2b760")

        val plan = planner.plan(release, pickedEpisode = 1, streamsByEpisode = streams)

        // The episodes the release group put out within the fixtures' first 30 streams.
        assertEquals(listOf(1, 2, 4, 5, 6, 9, 10), plan.filterIsInstance<EpisodePlan.Download>().map { it.episode.episode })
        assertEquals(listOf(3, 7, 8), plan.filterIsInstance<EpisodePlan.NeedsPick>().map { it.episode.episode })
        plan.filterIsInstance<EpisodePlan.Download>().drop(1).forEach { download ->
            assertEquals(EpisodeMatch.SameGroup, download.match)
            // The plain file name wins over a re-upload with a site tag in the same group.
            assertEquals(
                "severance.s02e%02d.1080p.web.h264-successfulcrab.mkv".format(download.episode.episode),
                download.stream.behaviorHints.filename,
            )
        }
        assertEquals(7, planner.coverage(release, pickedEpisode = 1, streamsByEpisode = streams))
    }

    @Test
    fun aReleaseOfTheSameGroupResolutionCodecAndSizeIsTakenAsSimilar() {
        // Its binge group spells the HDR formats, which the group's episodes 3 and 10 name differently.
        val release = stream(1, infoHash = "7904ff59")

        val plan = planner.plan(release, pickedEpisode = 1, streamsByEpisode = streams).associateBy { it.episode.episode }

        assertEquals(EpisodeMatch.SameGroup, assertIs<EpisodePlan.Download>(plan.getValue(4)).match)
        val third = assertIs<EpisodePlan.Download>(plan.getValue(3))
        assertEquals(EpisodeMatch.SimilarRelease, third.match)
        assertEquals("4788b07c", third.stream.infoHash?.take(8))
        // Of two similar ones, the one with more seeders.
        val tenth = assertIs<EpisodePlan.Download>(plan.getValue(10))
        assertEquals(EpisodeMatch.SimilarRelease, tenth.match)
        assertEquals("8952383c", tenth.stream.infoHash?.take(8))
    }

    @Test
    fun aSimilarReleaseMustMatchTheResolutionAndCodecAndSize() {
        val release = stream(1, infoHash = "a0d2b760")
        val sameGroup = stream(10, infoHash = "f6600869")
        val otherGroupStreams = streams.getValue(10) - sameGroup
        val ungrouped = sameGroup.copy(behaviorHints = sameGroup.behaviorHints.copy(bingeGroup = null))
        val tooLarge = ungrouped.copy(title = ungrouped.title?.replace("💾 5.68 GB", "💾 9.5 GB"))

        // The group's 2160p H.265 release of the episode is no 1080p H.264 one.
        assertIs<EpisodePlan.NeedsPick>(planTenth(release, otherGroupStreams))
        assertIs<EpisodePlan.NeedsPick>(planTenth(release, listOf(tooLarge)))
        val similar = assertIs<EpisodePlan.Download>(planTenth(release, listOf(ungrouped)))
        assertEquals(EpisodeMatch.SimilarRelease, similar.match)
    }

    @Test
    fun aStreamNamedForAnotherEpisodeNeverMatches() {
        val pack = stream(1, infoHash = "6505d025")

        val plan = planner.plan(pack, pickedEpisode = 1, streamsByEpisode = mapOf(2 to streams.getValue(1)))

        assertIs<EpisodePlan.NeedsPick>(plan[1])
    }

    @Test
    fun downloadedUnairedAndSpecialEpisodesAreLeftOut() {
        val planner = SeasonDownloadPlanner(
            listOf(
                SeasonEpisode(season = 0, episode = 1, isReleased = true, isDownloaded = false),
                SeasonEpisode(season = 2, episode = 3, isReleased = false, isDownloaded = false),
                SeasonEpisode(season = 2, episode = 2, isReleased = true, isDownloaded = true),
                SeasonEpisode(season = 2, episode = 1, isReleased = true, isDownloaded = false),
            ),
        )
        val pack = stream(1, infoHash = "6505d025")

        val plan = planner.plan(pack, pickedEpisode = 1, streamsByEpisode = streams)

        assertEquals(listOf(1), planner.targets.map { it.episode })
        assertEquals(listOf(1, 2, 3), plan.map { it.episode.episode })
        assertEquals(EpisodeMatch.Picked, assertIs<EpisodePlan.Download>(plan[0]).match)
        assertIs<EpisodePlan.AlreadyDownloaded>(plan[1])
        assertIs<EpisodePlan.NotAired>(plan[2])
        assertEquals(1, planner.coverage(pack, pickedEpisode = 1, streamsByEpisode = streams))
    }

    @Test
    fun theUsersOwnPickForAnEpisodeWins() {
        val pack = stream(1, infoHash = "6505d025")
        val own = stream(2, infoHash = "00d0ce83")

        val plan = planner.plan(pack, pickedEpisode = 1, streamsByEpisode = streams, picks = mapOf(2 to own))

        val second = assertIs<EpisodePlan.Download>(plan[1])
        assertEquals(EpisodeMatch.Picked, second.match)
        assertEquals(own, second.stream)
    }

    private fun planTenth(release: StreamItem, candidates: List<StreamItem>): EpisodePlan =
        planner.plan(release, pickedEpisode = 1, streamsByEpisode = mapOf(10 to candidates))[9]

    private fun stream(episode: Int, infoHash: String): StreamItem =
        streams.getValue(episode).single { it.infoHash?.startsWith(infoHash) == true }

    private fun fixture(name: String): List<StreamItem> =
        StreamParser.parse(
            payload = javaClass.getResource("/season-download/$name.json")!!.readText(),
            addonName = "Torrentio",
            addonId = "addon:torrentio",
        )
}
