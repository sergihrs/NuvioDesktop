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
    fun aLinkReadingTwiceTheBitrateIsSmooth() {
        val reading = read(target, samples(2.0, 2.0, 2.0, 2.0, 2.0, 2.0))

        assertEquals(2_000L, reading.firstByteMs)
        assertEquals(16_000_000.0, reading.bitsPerSecond, 1.0)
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
    fun theVideoHeldOrReadAheadLowersThePassBar() {
        // 0.98 of the bitrate: 9 s held of 2400 s want 0.996 of it; 120 s read ahead before playing want 0.95.
        val nearly = samples(*DoubleArray(9) { 0.98 })

        assertFalse(read(target, nearly).passes)
        assertTrue(readLinkProbe(target, nearly, null, emptyMap(), finished = true, aheadSeconds = 120).passes)
    }

    @Test
    fun theNoStallShareIsOneLessTheHeldPartOfTheRuntime() {
        assertEquals(1.0, noStallShare(heldSeconds = 0.0, runtimeSeconds = 2400.0), 1e-9)
        assertEquals(0.95, noStallShare(heldSeconds = 120.0, runtimeSeconds = 2400.0), 1e-9)
        assertEquals(0.0, noStallShare(heldSeconds = 3000.0, runtimeSeconds = 2400.0), 1e-9)
        // An unknown runtime asks for the full bitrate.
        assertEquals(1.0, noStallShare(heldSeconds = 120.0, runtimeSeconds = 0.0), 1e-9)
    }

    @Test
    fun theBytesToHoldForNoStallCountOnFourFifthsOfTheRate() {
        // At the bitrate, counted as 0.8 of it: a fifth of the 2400 s runtime, 480 s of 1 MB/s video.
        assertEquals(480_000_000L, target.noStallBytes(8_000_000.0))
        assertEquals(2_400_000_000L, target.noStallBytes(0.0))
        // Fast enough: the 5 s a start needs anyway.
        assertEquals(5_000_000L, target.noStallBytes(10_000_000.0))
    }

    @Test
    fun aRaceShowsPassingLinksFirstThenByTheRateShown() {
        val passingSlower = read(target("p"), samples(1.2, 1.2, 1.2, 1.2, 1.2, 1.2))
        val fastButShort = read(target("f"), samples(4.0))
        val slowest = read(target("s"), samples(0.2, 0.2, 0.2))

        assertEquals(listOf(passingSlower, fastButShort, slowest), raceOrder(listOf(slowest, fastButShort, passingSlower)))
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
    fun theBestLinkIsTheFastestAndTheEarlierOneOnATie() {
        val first = read(target, samples(3.0, 3.0, 3.0))
        val second = read(target("b"), samples(3.0, 3.0, 3.0))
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
        val probe = FakeProbe { passing(it) }
        val outcome = findBestLink(listOf(listOf(target)), memory, null, {}, probe = probe::probe)

        assertEquals(FinderOutcome.Found(passing(target), buffered = false), outcome)
        assertTrue(memory.isProven(target.infoHash))
        assertEquals(1, probe.probed.size)
    }

    @Test
    fun withNoPassingLinkTheNextResolutionRacesAndALinkThatPassesThereWins() = runTest {
        val uhd = List(3) { target("u$it", DebridStreamResolution.P2160) }
        val hd = List(3) { target("h$it", DebridStreamResolution.P1080) }
        val probe = FakeProbe { if (it.resolution == DebridStreamResolution.P1080) passing(it) else slow(it, 0.5) }
        val outcome = findBestLink(listOf(uhd, hd), memory(), null, {}, probe = probe::probe)

        assertEquals(listOf(uhd, hd), probe.probed)
        assertIs<FinderOutcome.Found>(outcome)
        assertEquals(hd[0], outcome.reading.target)
        assertFalse(outcome.buffered)
    }

    @Test
    fun withNoLinkPassingTheFastestBuffersAloneUntilItHoldsWhatItNeedsForNoStall() = runTest {
        val progress = mutableListOf<BufferProgress>()
        val probe = FakeProbe(soloBitsPerSecond = 0.9 * 8_000_000) { slow(it, 0.6) }

        val outcome = findBestLink(listOf(listOf(short)), memory(), null, {}, onBuffering = { progress += it }, probe = probe::probe)

        assertIs<FinderOutcome.Found>(outcome)
        assertTrue(outcome.buffered)
        assertEquals(listOf(listOf(short), listOf(short)), probe.probed)
        // 0.9 of the bitrate, counted as 0.72: 28 % of the 600 s runtime held first.
        assertEquals(168_000_000.0, progress.last().neededBytes.toDouble(), 1.0)
        assertTrue(progress.last().heldBytes >= progress.last().neededBytes)
        assertEquals(progress.size, probe.readOnCalls)
    }

    @Test
    fun playNowEndsTheBufferingAtOnce() = runTest {
        var calls = 0
        val probe = FakeProbe(soloBitsPerSecond = 0.9 * 8_000_000) { slow(it, 0.6) }

        val outcome = findBestLink(listOf(listOf(short)), memory(), null, {}, onBuffering = { calls++ }, playNow = { calls >= 3 }, probe = probe::probe)

        assertIs<FinderOutcome.Found>(outcome)
        assertEquals(3, probe.readOnCalls)
    }

    @Test
    fun bufferingThatWouldTakeOverTenMinutesStopsAfterItsFirstWindowOfSending() = runTest {
        val probe = FakeProbe(soloBitsPerSecond = 0.05 * 8_000_000) { slow(it, 0.6) }

        assertEquals(FinderOutcome.TooSlow, findBestLink(listOf(listOf(short)), memory(), null, {}, probe = probe::probe))
        // Its first byte came on the second ask; ten seconds of sending later it is judged.
        assertEquals(12, probe.readOnCalls)
    }

    @Test
    fun aBufferingLinkGetsItsFirstWindowCountedFromItsFirstByte() = runTest {
        // Silent for 20 s while its engine joins, then 0.9 of the bitrate: it buffers to the end.
        val probe = FakeProbe(soloBitsPerSecond = 0.9 * 8_000_000, silentSeconds = 20) { slow(it, 0.6) }

        val outcome = findBestLink(listOf(listOf(short)), memory(), null, {}, probe = probe::probe)

        assertIs<FinderOutcome.Found>(outcome)
        assertTrue(outcome.buffered)
    }

    @Test
    fun aBufferingLinkSilentForHalfAMinuteIsTooSlow() = runTest {
        val probe = FakeProbe(soloBitsPerSecond = 0.9 * 8_000_000, silentSeconds = 60) { slow(it, 0.6) }

        assertEquals(FinderOutcome.TooSlow, findBestLink(listOf(listOf(short)), memory(), null, {}, probe = probe::probe))
        assertEquals(SilentBufferSeconds, probe.readOnCalls)
    }

    @Test
    fun aRaceRateTooLowEvenForItsShareOfTheLineDoesNotStartBuffering() = runTest {
        // 1 % of the bitrate in a race of three: alone about 4 %, over 10 minutes to buffer.
        val race = listOf(short, target("b"), target("c"))
        val probe = FakeProbe(soloBitsPerSecond = 8_000_000.0) { slow(it, 0.01) }

        assertEquals(FinderOutcome.TooSlow, findBestLink(listOf(race), memory(), null, {}, probe = probe::probe))
        assertEquals(listOf(race), probe.probed)
    }

    @Test
    fun aNextEpisodeWinnerReadsAheadAndIsParked() = runTest {
        val probe = FakeProbe(soloBitsPerSecond = 16_000_000.0) { passing(it) }

        findBestLink(listOf(listOf(target)), memory(), null, {}, prebufferSeconds = 120, probe = probe::probe)

        val kept = probe.kept.single()
        assertTrue(kept.park)
        assertTrue(probe.lastHeld >= target.videoBytes(120))
    }

    @Test
    fun whenNoLinkSendsAnythingNothingPlaysAndTheyAreRememberedDead() = runTest {
        val memory = memory()
        val silent = { it: LinkProbeTarget ->
            readLinkProbe(it, List(10) { s -> LinkProbeSample((s + 1) * 1_000L, 0, 0, 0, 2) }, null, emptyMap(), true)
        }

        assertEquals(FinderOutcome.NothingSent, findBestLink(listOf(listOf(target)), memory, null, {}, probe = FakeProbe(reading = silent)::probe))
        assertTrue(memory.isDead(target.infoHash))
    }

    @Test
    fun withoutNetworkTheFinderStopsAfterOneRace() = runTest {
        var probed: List<List<LinkProbeTarget>> = emptyList()
        val offline = { it: LinkProbeTarget ->
            readLinkProbe(it, List(8) { s -> LinkProbeSample((s + 1) * 1_000L, 0, 0, 0, 0) }, null, emptyMap(), true)
        }
        val outcome = findBestLink(
            listOf(listOf(target), listOf(target("b", DebridStreamResolution.P1080), target("c", DebridStreamResolution.P1080))),
            memory(),
            null,
            {},
            probe = FakeProbe(reading = offline).also { probed = it.probed }::probe,
        )

        assertEquals(FinderOutcome.Offline, outcome)
        assertEquals(1, probed.size)
    }

    @Test
    fun aLinkRememberedAsProvenPlaysWithoutARaceUnlessTheMemoryIsToBeChecked() = runTest {
        val memory = memory()
        memory.prove(target.infoHash)
        val probe = FakeProbe { passing(it) }

        assertEquals(FinderOutcome.Remembered(target), findBestLink(listOf(listOf(target)), memory, null, {}, probe = probe::probe))
        assertTrue(probe.probed.isEmpty())
        findBestLink(listOf(listOf(target)), memory, null, {}, trustMemory = false, probe = probe::probe)
        assertEquals(1, probe.probed.size)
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
    fun withNothingAbove720pThe720pAndUnknownQualityLinksRaceAsTheLastRungs() = runTest {
        val hd = torrent("Show.S01E01.720p.HDTV.x264-AAA", seeders = 40, gigabytes = 0.7)
        val unknown = torrent("Show.S01E01.HDTV.x264-BBB", seeders = 30, gigabytes = 0.4)

        val rungs = bestLinkRungs(listOf(unknown, hd), runtimeMinutes = 42, expected = null, memory = memory())

        assertEquals(listOf(DebridStreamResolution.P720, DebridStreamResolution.UNKNOWN), rungs.map { it.single().resolution })
        val probe = FakeProbe { if (it.resolution == DebridStreamResolution.P720) passing(it) else slow(it, 0.5) }
        val outcome = findBestLink(rungs, memory(), null, {}, probe = probe::probe)
        assertIs<FinderOutcome.Found>(outcome)
        assertEquals(hd, outcome.reading.target.stream)
        assertEquals(listOf(listOf(rungs[0][0], rungs[1][0])), probe.probed)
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

    // Plays each race back with [reading]; a kept link reads on at [soloBitsPerSecond], asked before every second.
    private class FakeProbe(
        private val soloBitsPerSecond: Double = 0.0,
        // Seconds the kept link sends nothing at first, as an engine joining a swarm.
        private val silentSeconds: Int = 0,
        private val reading: (LinkProbeTarget) -> LinkReading,
    ) {
        val probed = mutableListOf<List<LinkProbeTarget>>()
        val kept = mutableListOf<Keep>()
        var readOnCalls = 0
        var lastHeld = 0L

        suspend fun probe(
            targets: List<LinkProbeTarget>,
            windowMs: Long,
            aheadSeconds: Int,
            onReadings: (List<LinkReading>) -> Unit,
            keep: (List<LinkReading>) -> Keep?,
        ): List<LinkReading> {
            probed += targets
            val readings = targets.map(reading)
            onReadings(readings)
            keep(readings)?.let { chosen ->
                kept += chosen
                // A link kept to buffer alone joins its swarm afresh.
                var held = if (windowMs == 0L) 0L else chosen.reading.heldBytes
                while (true) {
                    readOnCalls++
                    val silent = readOnCalls <= silentSeconds
                    if (!chosen.readOn(held, if (silent) 0.0 else soloBitsPerSecond)) break
                    if (!silent) held += (soloBitsPerSecond / 8).toLong()
                }
                lastHeld = held
            }
            return readings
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

    // 10 minutes of 1 MB/s video.
    private val short = LinkProbeTarget(
        stream = StreamItem(name = "Torrentio\nshort", addonName = "Torrentio", addonId = "addon:torrentio"),
        infoHash = "e".repeat(40),
        resolution = DebridStreamResolution.P1080,
        sizeBytes = 600_000_000,
        neededBitsPerSecond = 8_000_000.0,
    )

    private fun target(id: String, resolution: DebridStreamResolution = DebridStreamResolution.P2160) = LinkProbeTarget(
        stream = StreamItem(name = "Torrentio\n$id", addonName = "Torrentio", addonId = "addon:torrentio"),
        infoHash = id.repeat(40).take(40),
        resolution = resolution,
        sizeBytes = 2_400_000_000,
        neededBitsPerSecond = 8_000_000.0,
    )

    private fun torrent(release: String, seeders: Int, gigabytes: Double): StreamItem = StreamItem(
        name = "Torrentio\n" + listOf("2160p" to "4k", "1080p" to "1080p", "720p" to "720p")
            .firstOrNull { (tag, _) -> tag in release }?.second.orEmpty(),
        title = "$release\n👤 $seeders 💾 $gigabytes GB ⚙️ Tracker",
        infoHash = release.hashCode().toUInt().toString(16).padStart(40, '0'),
        addonName = "Torrentio",
        addonId = "addon:torrentio",
        behaviorHints = StreamBehaviorHints(filename = "$release.mkv"),
    )
}
