package com.nuvio.app.features.streams

import com.nuvio.app.features.debrid.DebridStreamResolution
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class BestLinkFinderTest {
    // 8 Mbit/s = 1 MB/s.
    private val target = target("a", DebridStreamResolution.P2160)

    @Test
    fun aSteadySwarmTwiceAsFastAsTheBitrateIsSmooth() {
        val reading = read(target, samples(2.0, 2.0, 2.0, 2.0, 2.0, 2.0), pieceBytes = 4L shl 20)

        assertEquals(2_000L, reading.firstByteMs)
        assertEquals(16_000_000.0, reading.sustainedBitsPerSecond, 1.0)
        assertEquals(2.0, reading.score, 0.01)
        assertTrue(reading.passes)
        assertEquals(LinkVerdict.SMOOTH, reading.verdict)
    }

    @Test
    fun aLinkJustKeepingUpPassesButOnlyTightly() {
        val reading = read(target, samples(1.1, 1.1, 1.1, 1.1, 1.1, 1.1))

        assertTrue(reading.passes)
        assertEquals(LinkVerdict.TIGHT, reading.verdict)
    }

    @Test
    fun aFastLinkThatHasNotYetBufferedFiveSecondsDoesNotPass() {
        val reading = read(target, samples(2.0, 2.0))

        assertFalse(reading.passes)
        assertEquals(LinkVerdict.TOO_SLOW, reading.verdict)
    }

    @Test
    fun burstsWithTheSameAverageScoreLowerThanASteadyRate() {
        val bursty = read(target, samples(5.0, 0.0, 0.0, 0.0, 5.0, 0.0, 0.0, 0.0))
        val steady = read(target, samples(1.25, 1.25, 1.25, 1.25, 1.25, 1.25, 1.25, 1.25))

        assertEquals(steady.sustainedBitsPerSecond, bursty.sustainedBitsPerSecond, 1.0)
        assertTrue(bursty.score < steady.score)
    }

    @Test
    fun aSingleSendingPeerAndBigPiecesLowerTheScore() {
        val many = read(target, samples(2.0, 2.0, 2.0, 2.0), pieceBytes = 1L shl 20)
        val one = read(target, samples(2.0, 2.0, 2.0, 2.0, peers = 1), pieceBytes = 16L shl 20)

        assertEquals(2.0, many.score, 0.01)
        assertEquals(2.0 * 0.5 * 0.8, one.score, 0.01)
    }

    @Test
    fun theMarginStopsCountingAtTheCap() {
        assertEquals(MarginCap, read(target, samples(20.0, 20.0, 20.0, 20.0)).score, 0.01)
    }

    @Test
    fun aSwarmThatSentNothingHasNoPeersOnceTheProbeEnds() {
        val silent = List(5) { LinkProbeSample((it + 1) * 1_000L, 0, 0, 0, networkReplies = 3) }

        assertEquals(LinkVerdict.WAITING, readLinkProbe(target, silent, null, emptyMap(), finished = false).verdict)
        val reading = readLinkProbe(target, silent, null, emptyMap(), finished = true)
        assertEquals(LinkVerdict.NO_PEERS, reading.verdict)
        assertNull(bestLink(listOf(reading)))
    }

    @Test
    fun withoutAnyTrackerOrDhtAnswerTheProbeIsOffline() {
        val cutOff = List(8) { LinkProbeSample((it + 1) * 1_000L, 0, 0, 0, networkReplies = 0) }

        assertEquals(LinkVerdict.OFFLINE, readLinkProbe(target, cutOff, null, emptyMap(), finished = true).verdict)
    }

    @Test
    fun theBestLinkIsTheHighestScoreAndTheEarlierOneOnATie() {
        val first = read(target, samples(20.0, 20.0, 20.0))
        val second = read(target("b"), samples(30.0, 30.0, 30.0))
        val slow = read(target("c"), samples(0.5, 0.5, 0.5))

        assertEquals(first, bestLink(listOf(slow, first, second)))
    }

    @Test
    fun aPassingLowerResolutionBeatsAFasterHigherOneThatDoesNotPass() {
        val fastButShort4k = read(target, samples(4.0))
        val passing1080 = read(target("b", DebridStreamResolution.P1080), samples(1.2, 1.2, 1.2, 1.2, 1.2, 1.2))

        assertEquals(passing1080, pickPassing(listOf(fastButShort4k, passing1080), episode = null))
    }

    @Test
    fun aPassingHigherResolutionBeatsAFasterLowerOne() {
        val passing4k = read(target, samples(1.2, 1.2, 1.2, 1.2, 1.2, 1.2))
        val fast1080 = read(target("b", DebridStreamResolution.P1080), samples(3.0, 3.0, 3.0, 3.0, 3.0, 3.0))

        assertEquals(passing4k, pickPassing(listOf(fast1080, passing4k), episode = null))
    }

    @Test
    fun ofTwoSmoothLinksThePackHoldingLaterEpisodesWins() {
        val episode = EpisodeKey(1, 3)
        val single = read(target, samples(3.0, 3.0, 3.0, 3.0, 3.0, 3.0))
        val pack = read(target("b"), samples(2.0, 2.0, 2.0, 2.0, 2.0, 2.0), episodeFiles = seasonFiles(1..8))
        val tightPack = read(target("c"), samples(1.1, 1.1, 1.1, 1.1, 1.1, 1.1), episodeFiles = seasonFiles(1..8))

        assertEquals(pack, pickPassing(listOf(single, pack), episode))
        assertEquals(single, pickPassing(listOf(single, tightPack), episode))
        // A pack ending at this episode holds nothing to come.
        val ended = pack.copy(episodeFiles = seasonFiles(1..3))
        assertEquals(single, pickPassing(listOf(single, ended), episode))
    }

    @Test
    fun aDoubtfulLinkWinsOnlyARaceOfDoubtfulLinks() {
        val doubtful = target("d").let { LinkProbeTarget(it.stream, it.infoHash, it.resolution, it.sizeBytes, it.neededBitsPerSecond, doubtful = true) }
        val fastDoubtful = read(doubtful, samples(3.0, 3.0, 3.0, 3.0, 3.0, 3.0))
        val trusted = read(target("b"), samples(1.2, 1.2, 1.2, 1.2, 1.2, 1.2))

        assertEquals(trusted, pickPassing(listOf(fastDoubtful, trusted), episode = null))
        assertNull(pickPassing(listOf(fastDoubtful, read(target("c"), samples(0.2, 0.2))), episode = null))
        assertEquals(fastDoubtful, pickPassing(listOf(fastDoubtful), episode = null))
    }

    @Test
    fun aRaceTakesTheTopThreeOrJoinsTheNextResolutionsBestTwo() {
        val uhd = List(4) { target("u$it", DebridStreamResolution.P2160) }
        val hd = List(4) { target("h$it", DebridStreamResolution.P1080) }

        assertEquals(uhd.take(3), nextRace(listOf(uhd, hd), emptySet()))
        assertEquals(uhd.take(2) + hd.take(2), nextRace(listOf(uhd.take(2), hd), emptySet()))
        assertEquals(uhd.take(1) + hd.take(2), nextRace(listOf(uhd.take(1), hd), emptySet()))
        assertEquals(hd.drop(2), nextRace(listOf(uhd.take(1), hd), (uhd.take(1) + hd.take(2)).map { it.infoHash }.toSet()))
    }

    @Test
    fun aPassingLinkPlaysAndIsRememberedAsProven() = runTest {
        val memory = memory()
        val probed = mutableListOf<List<LinkProbeTarget>>()
        val outcome = findBestLink(listOf(listOf(target)), memory, null, {}, probe = fakeProbe(probed) { passing(it) })

        assertEquals(FinderOutcome.Found(passing(target), slow = false, farBelow = false), outcome)
        assertTrue(memory.isProven(target.infoHash))
        assertEquals(1, probed.size)
    }

    @Test
    fun withNoPassingLinkTheNextResolutionRacesAndALinkThatPassesThereWins() = runTest {
        val uhd = List(3) { target("u$it", DebridStreamResolution.P2160) }
        val hd = List(3) { target("h$it", DebridStreamResolution.P1080) }
        val probed = mutableListOf<List<LinkProbeTarget>>()
        val outcome = findBestLink(listOf(uhd, hd), memory(), null, {}, probe = fakeProbe(probed) {
            if (it.resolution == DebridStreamResolution.P1080) passing(it) else slow(it, 0.5)
        })

        assertEquals(listOf(uhd, hd), probed)
        assertIs<FinderOutcome.Found>(outcome)
        assertEquals(hd[0], outcome.reading.target)
        assertFalse(outcome.slow)
    }

    @Test
    fun withLinksSendingButNonePassingTheBestPlaysWithANoteThatSaysHowFarBelowItIs() = runTest {
        val barely = findBestLink(listOf(listOf(target)), memory(), null, {}, probe = fakeProbe { slow(it, 0.6) })
        val farBelow = findBestLink(listOf(listOf(target)), memory(), null, {}, probe = fakeProbe { slow(it, 0.1) })

        assertEquals(FinderOutcome.Found(slow(target, 0.6), slow = true, farBelow = false), barely)
        assertEquals(FinderOutcome.Found(slow(target, 0.1), slow = true, farBelow = true), farBelow)
    }

    @Test
    fun whenNoLinkSendsAnythingNothingPlaysAndTheyAreRememberedDead() = runTest {
        val memory = memory()
        val silent = { it: LinkProbeTarget ->
            readLinkProbe(it, List(10) { s -> LinkProbeSample((s + 1) * 1_000L, 0, 0, 0, 2) }, null, emptyMap(), true)
        }

        assertEquals(FinderOutcome.NothingSent, findBestLink(listOf(listOf(target)), memory, null, {}, probe = fakeProbe(reading = silent)))
        assertTrue(memory.isDead(target.infoHash))
    }

    @Test
    fun withoutNetworkTheFinderStopsAfterOneRace() = runTest {
        val probed = mutableListOf<List<LinkProbeTarget>>()
        val offline = { it: LinkProbeTarget ->
            readLinkProbe(it, List(8) { s -> LinkProbeSample((s + 1) * 1_000L, 0, 0, 0, 0) }, null, emptyMap(), true)
        }
        val outcome = findBestLink(
            listOf(listOf(target), listOf(target("b", DebridStreamResolution.P1080), target("c", DebridStreamResolution.P1080))),
            memory(),
            null,
            {},
            probe = fakeProbe(probed, offline),
        )

        assertEquals(FinderOutcome.Offline, outcome)
        assertEquals(1, probed.size)
    }

    @Test
    fun aLinkRememberedAsProvenPlaysWithoutARaceUnlessTheMemoryIsToBeChecked() = runTest {
        val memory = memory()
        memory.prove(target.infoHash)
        val probed = mutableListOf<List<LinkProbeTarget>>()

        assertEquals(
            FinderOutcome.Remembered(target),
            findBestLink(listOf(listOf(target)), memory, null, {}, probe = fakeProbe(probed) { passing(it) }),
        )
        assertTrue(probed.isEmpty())
        findBestLink(listOf(listOf(target)), memory, null, {}, trustMemory = false, probe = fakeProbe(probed) { passing(it) })
        assertEquals(1, probed.size)
    }

    @Test
    fun rungsGoFromTheHighestResolutionKeepTheRankingsOrderAndLeaveDeadLinksOut() {
        val streams = listOf(
            torrent("Movie.2024.1080p.WEB-DL.x265-AAA", seeders = 300, gigabytes = 1.0),
            torrent("Movie.2024.2160p.WEB-DL.x265-BBB", seeders = 200, gigabytes = 6.0),
            torrent("Movie.2024.1080p.WEB-DL.x265-CCC", seeders = 250, gigabytes = 1.6),
            torrent("Movie.2024.2160p.WEB-DL.x265-DDD", seeders = 220, gigabytes = 4.5),
        )
        val memory = memory()

        val rungs = bestLinkRungs(streams, runtimeMinutes = 50, expected = null, memory = memory)

        assertEquals(listOf(DebridStreamResolution.P2160, DebridStreamResolution.P1080), rungs.map { it.first().resolution })
        assertEquals(listOf(streams[3], streams[1]), rungs[0].map { it.stream })
        assertEquals(listOf(streams[0], streams[2]), rungs[1].map { it.stream })
        assertEquals(4.5 * (1L shl 30) * 8 / 3000, rungs[0][0].neededBitsPerSecond, 1.0)

        memory.remember(listOf(readLinkProbe(rungs[0][0], List(10) { LinkProbeSample((it + 1) * 1_000L, 0, 0, 0, 2) }, null, emptyMap(), true)))
        assertEquals(listOf(streams[1]), bestLinkRungs(streams, 50, null, memory)[0].map { it.stream })
    }

    @Test
    fun aTorrentKnownToHaveBigPiecesRanksAfterTheOtherWellSeededOnes() {
        val small = torrent("Movie.2024.1080p.WEB-DL.x265-AAA", seeders = 300, gigabytes = 1.0)
        val bigger = torrent("Movie.2024.1080p.WEB-DL.x265-BBB", seeders = 250, gigabytes = 1.6)
        val pieces = mapOf(small.p2pInfoHash to (16L shl 20), bigger.p2pInfoHash to (2L shl 20))

        val ranked = rankStreams(listOf(small, bigger), runtimeMinutes = 50, pieceBytes = { pieces[it] })

        assertEquals(listOf(bigger, small), ranked.getValue(DebridStreamResolution.P1080).map { it.stream })
    }

    @Test
    fun aStreamNamedForAnotherTitleRanksLastAndLosesTheRecommendation() {
        val wrong = torrent("One.Piece.2023.S02E01.1080p.WEB-DL.x265-AAA", seeders = 900, gigabytes = 0.9)
        val right = torrent("Arcane.S02E01.1080p.WEB-DL.x265-BBB", seeders = 400, gigabytes = 1.2)

        val recommendation = recommendStreams(listOf(wrong, right), 40, ExpectedRelease("Arcane", season = 2, episode = 1))

        assertEquals(setOf(right), recommendation.recommended)
        assertEquals(listOf(right, wrong), rankStreams(listOf(wrong, right), 40, ExpectedRelease("Arcane", season = 2, episode = 1))
            .getValue(DebridStreamResolution.P1080).map { it.stream })
    }

    private fun fakeProbe(
        probed: MutableList<List<LinkProbeTarget>> = mutableListOf(),
        reading: (LinkProbeTarget) -> LinkReading,
    ): suspend (List<LinkProbeTarget>, (List<LinkReading>) -> Unit, (List<LinkReading>) -> LinkReading?, Int) -> List<LinkReading> =
        { targets, onReadings, keep, _ ->
            probed += targets
            targets.map(reading).also { readings ->
                onReadings(readings)
                keep(readings)
            }
        }

    private fun passing(target: LinkProbeTarget) = read(target, samples(2.0, 2.0, 2.0, 2.0, 2.0, 2.0, 2.0, 2.0, 2.0))

    // Sends at [share] of the bitrate for the whole window.
    private fun slow(target: LinkProbeTarget, share: Double) = read(target, samples(*DoubleArray(9) { share }))

    private fun memory(): LinkMemory {
        var stored: String? = null
        return LinkMemory(load = { stored }, save = { stored = it }, now = { 1_000_000L })
    }

    private fun read(
        target: LinkProbeTarget,
        samples: List<LinkProbeSample>,
        pieceBytes: Long? = null,
        episodeFiles: Map<EpisodeKey, EpisodeFile> = emptyMap(),
    ) = readLinkProbe(target, samples, pieceBytes, episodeFiles, finished = true)

    private fun samples(vararg megabytesPerSecond: Double, peers: Int = 4) = buildList {
        var total = 0L
        add(LinkProbeSample(1_000, 0, 0, 0, 1))
        megabytesPerSecond.forEach { rate ->
            total += (rate * 1_000_000).toLong()
            add(LinkProbeSample((size + 1) * 1_000L, total, peers, peers, 1))
        }
    }

    private fun seasonFiles(episodes: IntRange) =
        episodes.associate { EpisodeKey(1, it) to EpisodeFile(it - 1, "Show.S01E${it.toString().padStart(2, '0')}.mkv") }

    private fun target(id: String, resolution: DebridStreamResolution = DebridStreamResolution.P2160) = LinkProbeTarget(
        stream = StreamItem(name = "Torrentio\n$id", addonName = "Torrentio", addonId = "addon:torrentio"),
        infoHash = id.repeat(40).take(40),
        resolution = resolution,
        sizeBytes = 2_400_000_000,
        neededBitsPerSecond = 8_000_000.0,
    )

    private fun torrent(release: String, seeders: Int, gigabytes: Double): StreamItem = StreamItem(
        name = "Torrentio\n${if ("2160p" in release) "4k" else "1080p"}",
        title = "$release\n👤 $seeders 💾 $gigabytes GB ⚙️ Tracker",
        infoHash = release.hashCode().toUInt().toString(16).padStart(40, '0'),
        addonName = "Torrentio",
        addonId = "addon:torrentio",
        behaviorHints = StreamBehaviorHints(filename = "$release.mkv"),
    )
}
