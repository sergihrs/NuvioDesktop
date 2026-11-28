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
    fun aLinkPassesOnceItHoldsFiveSecondsReadAtAQuarterAboveItsBitrate() {
        val reading = read(target, samples(1.3, 1.3, 1.3, 1.3))

        assertEquals(2_000L, reading.firstByteMs)
        assertEquals(10_400_000.0, reading.bitsPerSecond, 1.0)
        assertTrue(reading.passes)
        assertEquals(LinkVerdict.PASSES, reading.verdict)
    }

    @Test
    fun aLinkJustKeepingUpDoesNotPass() {
        val reading = read(target, samples(*DoubleArray(14) { 1.2 }))

        assertFalse(reading.passes)
        assertEquals(LinkVerdict.TOO_SLOW, reading.verdict)
    }

    @Test
    fun aLinkRampingUpPassesOnItsLastFiveSeconds() {
        // 0.2, then 1.4 MB/s from the fifth second: 1.15 MB/s on average by the tenth, 1.4 over its last five.
        val ramping = read(target, samples(0.2, 0.2, 0.2, 0.2, 1.4, 1.4, 1.4, 1.4, 1.4))
        assertTrue(ramping.bitsPerSecond < 10_000_000)
        assertEquals(11_200_000.0, ramping.recentBitsPerSecond, 1.0)
        assertTrue(ramping.passes)
        assertTrue(ramping.rising)
        // Steady at 1.2: neither rate passes, and it does not rise.
        val steady = read(target, samples(*DoubleArray(12) { 1.2 }))
        assertFalse(steady.passes)
        assertFalse(steady.rising)
    }

    @Test
    fun aTryRunsOnPastFifteenSecondsOnlyWhileItsRateRisesAndNeverPastThirty() {
        val rising = read(target, samples(0.1, 0.1, 0.1, 0.1, 0.1, 0.2, 0.3, 0.4, 0.5, 0.6))
        val flat = read(target, samples(*DoubleArray(10) { 0.5 }))

        assertTrue(rising.rising)
        assertTrue(rising.triesOn(20_000))
        assertFalse(rising.triesOn(MaxTryMs))
        assertTrue(flat.triesOn(14_000))
        assertFalse(flat.triesOn(TryWindowMs))
    }

    @Test
    fun aLinkWithoutPeerOrByteAfterTenSecondsIsGivenUpEarly() {
        assertFalse(noPeerYet(heldBytes = 0, peers = 0, elapsedMs = 9_000))
        assertTrue(noPeerYet(heldBytes = 0, peers = 0, elapsedMs = 10_000))
        assertFalse(noPeerYet(heldBytes = 0, peers = 1, elapsedMs = 14_000))
        assertFalse(noPeerYet(heldBytes = 1, peers = 0, elapsedMs = 14_000))
    }

    @Test
    fun aFastLinkThatHasNotYetReadFiveSecondsOfVideoDoesNotPass() {
        val reading = read(target, samples(2.0, 2.0))

        assertFalse(reading.passes)
        assertTrue(read(target, samples(2.0, 2.0, 2.0)).passes)
    }

    @Test
    fun theRateCountsFromTheReadingBeforeTheFirstByte() {
        // Silent for 3 s while the engine joins: the rate counts the 4 s since, not the 6 s since the start.
        val joining = listOf(0L, 0L, 0L, 1_000_000L, 2_000_000L, 4_000_000L, 6_000_000L)
            .mapIndexed { second, bytes -> LinkProbeSample((second + 1) * 1_000L, bytes, 1) }

        assertEquals(12_000_000.0, rateSinceFirstByte(joining), 1.0)
        assertEquals(0.0, rateSinceFirstByte(joining.take(3)))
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
    fun aSwarmThatSentNothingHasNoPeersOnceItsTryEnds() {
        val silent = List(5) { LinkProbeSample((it + 1) * 1_000L, 0, networkReplies = 3) }

        assertEquals(LinkVerdict.WAITING, readLinkProbe(target, silent, null, emptyMap(), finished = false).verdict)
        val reading = readLinkProbe(target, silent, null, emptyMap(), finished = true)
        assertEquals(LinkVerdict.NO_PEERS, reading.verdict)
        assertNull(quickestToBuffer(listOf(reading)))
    }

    @Test
    fun withoutAnyTrackerOrDhtAnswerTheTryIsOffline() {
        val cutOff = List(8) { LinkProbeSample((it + 1) * 1_000L, 0, networkReplies = 0) }

        assertEquals(LinkVerdict.OFFLINE, readLinkProbe(target, cutOff, null, emptyMap(), finished = true).verdict)
    }

    @Test
    fun theFallbackGoesByTheRecentRate() {
        // Ramping to 0.98 of its bitrate over the last five seconds (ready in 9 minutes), against a link holding 0.6
        // throughout (35 minutes).
        val ramping = read(target, samples(0.05, 0.05, 0.05, 0.05, 0.05, 0.98, 0.98, 0.98, 0.98, 0.98))
        val steady = read(target("b"), samples(*DoubleArray(10) { 0.6 }))

        assertTrue(ramping.bitsPerSecond < steady.bitsPerSecond)
        assertEquals(ramping, quickestToBuffer(listOf(steady, ramping)))
        assertFalse(tooSlowToBuffer(ramping))
    }

    @Test
    fun theFallbackIsTheLinkReadySoonestAtItsOwnRateAndTheEarlierOneOnATie() {
        val first = read(target, samples(1.0, 1.0, 1.0))
        val second = read(target("b"), samples(1.0, 1.0, 1.0))
        // Twice as fast, but a quarter of what its 64 Mbit/s needs: over ten minutes to buffer.
        val fasterUhd = read(target("c").needing(64_000_000.0), samples(2.0, 2.0, 2.0))

        assertEquals(first, quickestToBuffer(listOf(fasterUhd, first, second)))
        assertFalse(tooSlowToBuffer(first))
        assertTrue(tooSlowToBuffer(fasterUhd))
    }

    @Test
    fun linksAreTriedOneAtATimeAndTheFirstToPassIsKeptAndRememberedAsProven() = runTest {
        val memory = memory()
        val queue = listOf(target("a"), target("b"), target("c"))
        val probe = FakeProbe { if (it.infoHash == queue[1].infoHash) passing(it) else slow(it, 0.5) }

        val outcome = findBestLink(queue, memory, probe = probe::probe)

        assertIs<FinderOutcome.Found>(outcome)
        assertEquals(queue[1], outcome.reading.target)
        assertEquals(queue.take(2), probe.probed)
        assertEquals(listOf(true, true), probe.tryings)
        assertTrue(memory.isProven(queue[1].infoHash))
        assertFalse(memory.isProven(queue[0].infoHash))
    }

    @Test
    fun withNoLinkPassingTheFastestTriedBuffersAloneUntilItHoldsWhatItNeedsForNoStall() = runTest {
        val progress = mutableListOf<BufferProgress>()
        val slower = target("b")
        val probe = FakeProbe(soloBitsPerSecond = 0.9 * 8_000_000) { if (it === short) slow(it, 0.6) else slow(it, 0.3) }

        val outcome = findBestLink(listOf(slower, short), memory(), onBuffering = { progress += it }, probe = probe::probe)

        assertIs<FinderOutcome.Found>(outcome)
        assertEquals(short, outcome.reading.target)
        assertEquals(listOf(slower, short, short), probe.probed)
        assertFalse(probe.tryings.last())
        // 0.9 of the bitrate, counted as 0.72: 28 % of the 600 s runtime held first.
        assertEquals(168_000_000.0, progress.last().neededBytes.toDouble(), 1.0)
        assertTrue(progress.last().heldBytes >= progress.last().neededBytes)
        assertEquals(progress.size, probe.readOnCalls)
    }

    @Test
    fun playNowEndsTheBufferingAtOnce() = runTest {
        var calls = 0
        val probe = FakeProbe(soloBitsPerSecond = 0.9 * 8_000_000) { slow(it, 0.6) }

        val outcome = findBestLink(listOf(short), memory(), onBuffering = { calls++ }, playNow = { calls >= 3 }, probe = probe::probe)

        assertIs<FinderOutcome.Found>(outcome)
        assertEquals(3, probe.readOnCalls)
    }

    @Test
    fun bufferingThatWouldTakeOverTenMinutesStopsAfterItsFirstWindowOfSending() = runTest {
        val probe = FakeProbe(soloBitsPerSecond = 0.05 * 8_000_000) { slow(it, 0.6) }

        assertEquals(FinderOutcome.TooSlow, findBestLink(listOf(short), memory(), probe = probe::probe))
        // Its first byte came on the second ask; ten seconds of sending later it is judged.
        assertEquals(12, probe.readOnCalls)
    }

    @Test
    fun aBufferingLinkGetsItsFirstWindowCountedFromItsFirstByte() = runTest {
        // Silent for 20 s while its engine joins, then 0.9 of the bitrate: it buffers to the end.
        val probe = FakeProbe(soloBitsPerSecond = 0.9 * 8_000_000, silentSeconds = 20) { slow(it, 0.6) }

        assertIs<FinderOutcome.Found>(findBestLink(listOf(short), memory(), probe = probe::probe))
    }

    @Test
    fun aBufferingLinkSilentForHalfAMinuteIsTooSlow() = runTest {
        val probe = FakeProbe(soloBitsPerSecond = 0.9 * 8_000_000, silentSeconds = 60) { slow(it, 0.6) }

        assertEquals(FinderOutcome.TooSlow, findBestLink(listOf(short), memory(), probe = probe::probe))
        assertEquals(SilentBufferSeconds, probe.readOnCalls)
    }

    @Test
    fun aTriedRateTooLowToBufferInTenMinutesDoesNotStartBuffering() = runTest {
        val probe = FakeProbe(soloBitsPerSecond = 8_000_000.0) { slow(it, 0.01) }

        assertEquals(FinderOutcome.TooSlow, findBestLink(listOf(short), memory(), probe = probe::probe))
        assertEquals(listOf(short), probe.probed)
    }

    @Test
    fun aNextEpisodeLinkThatPassesReadsAheadAndIsParked() = runTest {
        val probe = FakeProbe(soloBitsPerSecond = 16_000_000.0) { passing(it) }

        findBestLink(listOf(target), memory(), prebufferSeconds = 120, probe = probe::probe)

        val kept = probe.kept.single()
        assertTrue(kept.park)
        assertTrue(probe.lastHeld >= target.videoBytes(120))
    }

    @Test
    fun whenNoLinkSendsAnythingNothingPlaysAndTheyAreRememberedDead() = runTest {
        val memory = memory()
        val silent = { it: LinkProbeTarget ->
            readLinkProbe(it, List(10) { s -> LinkProbeSample((s + 1) * 1_000L, 0, 2) }, null, emptyMap(), true)
        }

        assertEquals(FinderOutcome.NothingSent, findBestLink(listOf(target), memory, probe = FakeProbe(reading = silent)::probe))
        assertTrue(memory.isDead(target.infoHash))
    }

    @Test
    fun withoutNetworkTheFinderStopsAfterOneTry() = runTest {
        val offline = { it: LinkProbeTarget ->
            readLinkProbe(it, List(8) { s -> LinkProbeSample((s + 1) * 1_000L, 0, 0) }, null, emptyMap(), true)
        }
        val probe = FakeProbe(reading = offline)

        assertEquals(FinderOutcome.Offline, findBestLink(listOf(target, target("b")), memory(), probe = probe::probe))
        assertEquals(listOf(target), probe.probed)
    }

    @Test
    fun theQueueTriesTwo4kBySeedersThenThe1080pPickAndTheMostSeededThenOne720p() {
        val uhd = listOf(
            torrent("Movie.2024.2160p.WEB-DL.x265-AAA", seeders = 120, gigabytes = 9.0),
            torrent("Movie.2024.2160p.BluRay.x265-BBB", seeders = 300, gigabytes = 12.0),
            torrent("Movie.2024.2160p.WEB-DL.x265-CCC", seeders = 200, gigabytes = 10.0),
        )
        val hd = listOf(
            torrent("Movie.2024.1080p.WEB-DL.x265-DDD", seeders = 400, gigabytes = 2.0),
            torrent("Movie.2024.1080p.BluRay.x264-EEE", seeders = 700, gigabytes = 9.0),
            torrent("Movie.2024.1080p.WEB-DL.x265-FFF", seeders = 380, gigabytes = 1.8),
        )
        val sd = listOf(
            torrent("Movie.2024.720p.WEB-DL.x264-GGG", seeders = 300, gigabytes = 1.2),
            torrent("Movie.2024.720p.WEB-DL.x264-HHH", seeders = 100, gigabytes = 1.0),
        )
        val unknown = torrent("Movie.2024.WEB-DL.x264-III", seeders = 500, gigabytes = 1.0)

        val queue = bestLinkQueue(uhd + hd + sd + unknown, runtimeMinutes = 100, expected = null, memory = memory())

        // 1080p: the ranking's pick (the smallest well-seeded one) and the most seeded.
        assertEquals(listOf(uhd[1], uhd[2], hd[2], hd[1], sd[0]), queue.map { it.stream })
        assertEquals(12.0 * (1L shl 30) * 8 / 6000, queue[0].neededBitsPerSecond, 1.0)
        assertEquals(DebridStreamResolution.P2160, queue[0].resolution)
    }

    @Test
    fun theRankingsPickOf1080pComesOnceWhenItIsAlsoTheMostSeededAndTheNextLinkBacksItUp() {
        val hd = torrent("Movie.2024.1080p.WEB-DL.x265-AAA", seeders = 400, gigabytes = 2.0)
        val other = torrent("Movie.2024.1080p.WEB-DL.x265-BBB", seeders = 300, gigabytes = 2.5)

        assertEquals(listOf(hd, other), bestLinkQueue(listOf(hd, other), 100, null, memory()).map { it.stream })
    }

    @Test
    fun withFewerThanFiveTorrentsPickedTheNext1080pAnd720pLinksMakeUpFiveButNo4k() {
        // "One Piece" S01E01, 2026-11-28: the 1080p pick was also the most seeded, so one link was tried of 156.
        val batch = torrent("One Piece (0001-1071) [1080p][HEVC x265]", seeders = 160, gigabytes = 0.45)
        val sameBatchOtherFile = batch.copy(fileIdx = 7)
        val hd = (1..5).map { torrent("One.Piece.001.1080p.WEB.x264-G$it", seeders = 60 - it, gigabytes = 0.5) }
        val sd = torrent("One.Piece.001.720p.WEB.x264-SD", seeders = 90, gigabytes = 0.3)
        val uhd = (1..3).map { torrent("One.Piece.001.2160p.WEB.x265-U$it", seeders = 900, gigabytes = 3.0 + it) }

        val queue = bestLinkQueue(listOf(batch, sameBatchOtherFile, sd) + hd + uhd, 24, null, memory())

        assertEquals(
            listOf(uhd[0], uhd[1], batch, sd, hd[0]).map { it.p2pInfoHash },
            queue.map { it.infoHash },
        )
        val onlyHd = bestLinkQueue(listOf(batch, sameBatchOtherFile) + hd, 24, null, memory())
        assertEquals(listOf(batch, hd[0], hd[1], hd[2], hd[3]).map { it.p2pInfoHash }, onlyHd.map { it.infoHash })
    }

    @Test
    fun a4kWhoseListEntryShowsNoReal4kIsNeverTried() {
        val real = torrent("Movie.2024.2160p.WEB-DL.x265-AAA", seeders = 100, gigabytes = 9.0)
        val ai = torrent("Movie.2024.2160p.AI.Upscale.x265-BBB", seeders = 900, gigabytes = 9.0)
        val aiTag = torrent("Movie.2024.2160p.WEB-DL.AI.x265-CCC", seeders = 900, gigabytes = 9.0)
        val cut = torrent("Movie.2024.2160p.UHD.BDRip.1080p.x265-DDD", seeders = 900, gigabytes = 9.0)
        // 6 GiB over 100 minutes: 8.6 Mbit/s, 7.7 of video.
        val starved = torrent("Movie.2024.2160p.WEB-DL.x265-EEE", seeders = 900, gigabytes = 6.0)

        val queue = bestLinkQueue(listOf(ai, aiTag, cut, starved, real), 100, null, memory())

        assertEquals(listOf(real), queue.filter { it.resolution == DebridStreamResolution.P2160 }.map { it.stream })
        assertTrue(queue.none { it.stream === ai || it.stream === aiTag || it.stream === starved })
    }

    @Test
    fun theRealUhdFloorIsTenMbitOfHevcVideoWithAv1AndH264CountedByTheirGain() {
        fun kept(release: String, gigabytes: Double) =
            bestLinkQueue(listOf(torrent(release, seeders = 900, gigabytes = gigabytes)), 100, null, memory()).isNotEmpty()

        // Over 100 minutes, 1 GiB is 1.43 Mbit/s and 0.9 of it video. HEVC needs 7.8 GiB, AV1 6.2, H.264 12.4.
        assertFalse(kept("Movie.2024.2160p.WEB-DL.x265-AAA", 7.6))
        assertTrue(kept("Movie.2024.2160p.WEB-DL.x265-AAA", 7.9))
        assertFalse(kept("Movie.2024.2160p.WEB-DL.AV1-BBB", 6.1))
        assertTrue(kept("Movie.2024.2160p.WEB-DL.AV1-BBB", 6.3))
        assertFalse(kept("Movie.2024.2160p.WEB-DL.x264-CCC", 12.2))
        assertTrue(kept("Movie.2024.2160p.WEB-DL.x264-CCC", 12.6))
        // No codec named: counted as HEVC.
        assertTrue(kept("Movie.2024.2160p.WEB-DL-DDD", 7.9))
    }

    @Test
    fun a4kWithFewerListedSeedersThanItsMbitPerSecondIsNotTried() {
        // 20 GiB over 100 minutes: 28.6 Mbit/s.
        assertTrue(bestLinkQueue(listOf(torrent("Movie.2024.2160p.BluRay.x265-AAA", 29, 20.0)), 100, null, memory()).isNotEmpty())
        assertTrue(bestLinkQueue(listOf(torrent("Movie.2024.2160p.BluRay.x265-AAA", 28, 20.0)), 100, null, memory()).isEmpty())
        // 1080p needs no such share.
        assertTrue(bestLinkQueue(listOf(torrent("Movie.2024.1080p.BluRay.x265-BBB", 6, 20.0)), 100, null, memory()).isNotEmpty())
    }

    @Test
    fun unknownResolutionIsTriedOnlyAfterEveryOtherLink() {
        val hd = torrent("Show.S01E01.720p.HDTV.x264-AAA", seeders = 40, gigabytes = 0.7)
        val unknown = torrent("Show.S01E01.HDTV.x264-BBB", seeders = 30, gigabytes = 0.4)

        assertEquals(listOf(hd, unknown), bestLinkQueue(listOf(unknown, hd), 42, null, memory()).map { it.stream })
        val alone = bestLinkQueue(listOf(unknown), 42, null, memory())
        assertEquals(listOf(DebridStreamResolution.UNKNOWN), alone.map { it.resolution })
    }

    @Test
    fun linksFoundDeadALittleAgoAreLeftOut() {
        val memory = memory()
        val first = torrent("Movie.2024.1080p.WEB-DL.x265-AAA", seeders = 300, gigabytes = 1.0)
        val second = torrent("Movie.2024.720p.WEB-DL.x264-BBB", seeders = 250, gigabytes = 0.8)
        val queue = bestLinkQueue(listOf(first, second), 50, null, memory)

        memory.remember(readLinkProbe(queue[0], List(10) { LinkProbeSample((it + 1) * 1_000L, 0, 2) }, null, emptyMap(), true))

        assertEquals(listOf(second), bestLinkQueue(listOf(first, second), 50, null, memory).map { it.stream })
    }

    @Test
    fun aLinkWhoseFileIsAnotherShowIsNeverTriedThoughItIsTheOnlyOther4k() {
        // Arcane S02E05 with the user's quality filter, 2026-11-27: the 4K "Arcane.2021.S02…-Vyndros" holds One
        // Piece's S02E05 and played second, before the 1080p links.
        val queue = bestLinkQueue(arcaneS02E05, 43, arcaneS02E05Release, memory())

        assertEquals(listOf(TheBlackKing4k, Flux1080p, SuccessfulCrab1080p), queue.map { it.infoHash })
    }

    @Test
    fun aRememberedLinkWhoseFileIsAnotherShowDoesNotLead() {
        // The reuse-last-link entry the user's S02E05 left behind.
        val queue = bestLinkQueue(arcaneS02E05, 43, arcaneS02E05Release, memory(), first = OnePiece4k)

        assertEquals(listOf(TheBlackKing4k, Flux1080p, SuccessfulCrab1080p), queue.map { it.infoHash })
        // A remembered link whose name fits still leads.
        assertEquals(
            listOf(Flux1080p, TheBlackKing4k, SuccessfulCrab1080p),
            bestLinkQueue(arcaneS02E05, 43, arcaneS02E05Release, memory(), first = Flux1080p).map { it.infoHash },
        )
    }

    @Test
    fun theNextEpisodeIsNeverFoundInAPlayingTorrentWhoseFileIsAnotherShow() = runTest {
        // The next episode prepared while the One Piece torrent plays, which leads its queue only when it qualifies:
        // at 7.2 Mbit/s the 4K fails its try and the 1080p passes, the One Piece link is never tried.
        val queue = bestLinkQueue(arcaneS02E05, 43, arcaneS02E05Release, memory(), first = OnePiece4k)
        val probe = FakeProbe(soloBitsPerSecond = 7_200_000.0) { slow(it, 0.9) }

        val outcome = findBestLink(queue, memory(), prebufferSeconds = 120, probe = probe::probe)

        assertEquals(listOf(TheBlackKing4k, Flux1080p), probe.probed.map { it.infoHash })
        assertEquals(Flux1080p, assertIs<FinderOutcome.Found>(outcome).reading.target.infoHash)
    }

    @Test
    fun withNoLinkWhoseNameFitsNoneIsTriedAndTheListIsLeftToTheUser() {
        val doubtful = arcaneS02E05.filter { it.p2pInfoHash == OnePiece4k } +
            torrent("One.Piece.2023.S02E05.1080p.WEB-DL.x265-AAA", seeders = 300, gigabytes = 1.6)

        assertTrue(bestLinkQueue(doubtful, 43, arcaneS02E05Release, memory()).isEmpty())
    }

    @Test
    fun aMovieNamedWithAnotherYearIsTriedOnlyAfterEveryLinkWhoseNameFits() {
        val release = ExpectedRelease("Pulse", year = 2005)
        val anotherYear4k = torrent("Pulse.2001.2160p.BluRay.x265-AAA", seeders = 400, gigabytes = 20.0)
        val fits1080p = torrent("Pulse.2005.1080p.BluRay.x264-BBB", seeders = 100, gigabytes = 2.0)
        val anotherTitle = torrent("Kairo.2001.1080p.BluRay.x264-CCC", seeders = 300, gigabytes = 2.0)
        val streams = listOf(anotherYear4k, fits1080p, anotherTitle)

        // Last even when remembered; alone, it is still played without a pick.
        assertEquals(
            listOf(fits1080p.p2pInfoHash, anotherYear4k.p2pInfoHash),
            bestLinkQueue(streams, 100, release, memory(), first = anotherYear4k.p2pInfoHash).map { it.infoHash },
        )
        assertEquals(
            listOf(anotherYear4k.p2pInfoHash),
            bestLinkQueue(listOf(anotherYear4k, anotherTitle), 100, release, memory()).map { it.infoHash },
        )
    }

    @Test
    fun aRememberedLinkLeadsWhenListedAndOtherwiseTheQueueIsAsUsual() {
        val uhd = torrent("Show.S01E02.2160p.WEB-DL.x265-AAA", seeders = 300, gigabytes = 4.0)
        val pack = torrent("Show.S01.1080p.WEB-DL.x265-BBB", seeders = 50, gigabytes = 1.0)

        val queue = bestLinkQueue(listOf(uhd, pack), 40, null, memory(), first = pack.p2pInfoHash)

        assertEquals(listOf(pack, uhd), queue.map { it.stream })
        assertEquals(listOf(uhd, pack), bestLinkQueue(listOf(uhd, pack), 40, null, memory(), first = "f".repeat(40)).map { it.stream })
    }

    @Test
    fun aRememberedPackOfStarved4kIsNotTriedAtAll() {
        // Arcane S1E7 (40 min): the Z@X season pack lists 1.17 GB for the episode, 3.8 Mbit/s of video, and was the
        // show's remembered pack; the Blu-ray's 25 Mbit/s plays and a 1080p WEB-DL backs it up.
        val zx = torrent(
            "Arcane S01 2160p NF WEB-DL Z@X\nArcane.League.of.Legends.2021.S01E07.The.Boy.Savior.2160P.UHD.HEVC.10Bit.NF.WEB-DL.DDP5.1-Z@X",
            seeders = 60,
            gigabytes = 1.17,
        )
        val bluray = torrent("Arcane.S01E07.2160p.BluRay.REMUX.HEVC.DV-AAA", seeders = 40, gigabytes = 8.0)
        val web = torrent("Arcane.S01E07.1080p.NF.WEB-DL.x264-BBB", seeders = 80, gigabytes = 1.4)

        val queue = bestLinkQueue(
            listOf(zx, bluray, web),
            40,
            ExpectedRelease("Arcane", season = 1, episode = 7),
            memory(),
            first = zx.p2pInfoHash,
        )

        assertEquals(listOf(bluray, web), queue.map { it.stream })
    }

    @Test
    fun theNextEpisodesQueueLeadsWithThePlayingPackOnlyWhenItPassesTheRules() {
        // Episode 8's list while episode 7 plays from a season pack: 4K packs, one sound and one starved.
        val sound = torrent("Show S01 2160p WEB-DL x265-AAA\nShow.S01E08.2160p.WEB-DL.x265-AAA", seeders = 30, gigabytes = 4.0)
        val starved = torrent("Show S01 2160p WEB-DL x265-BBB\nShow.S01E08.2160p.WEB-DL.x265-BBB", seeders = 90, gigabytes = 1.2)
        val single = torrent("Show.S01E08.2160p.WEB-DL.x265-CCC", seeders = 80, gigabytes = 5.0)
        val streams = listOf(sound, starved, single)
        val expected = ExpectedRelease("Show", season = 1, episode = 8)

        assertEquals(listOf(sound, single), bestLinkQueue(streams, 40, expected, memory(), first = sound.p2pInfoHash).map { it.stream })
        assertEquals(listOf(single, sound), bestLinkQueue(streams, 40, expected, memory(), first = starved.p2pInfoHash).map { it.stream })
    }

    // Part of the public Torrentio list of Arcane S02E05 (2026-11-27), within the user's quality filter: their queue
    // that evening was TheBlackKing4k, OnePiece4k, Flux1080p.
    private val arcaneS02E05 = StreamParser.parse(
        """{"streams":[
            {"name":"Torrentio\n4k","title":"Arcane.2021.S02.2160p.10bit.NF.WEBRip.DDP5.1.HEVC.x265-Vyndros\nOne.Piece.(2023).S02E05.Wax.On.Wax.Off.2160p.10bit.NF.WEB-DL.DDP5.1.HEVC-Vyndros.mkv\n👤 61 💾 4.13 GB ⚙️ ThePirateBay","infoHash":"c1556503b936761b2d548e9de7d553d3b38ff63d","fileIdx":0,"behaviorHints":{"bingeGroup":"torrentio|c1556503b936761b2d548e9de7d553d3b38ff63d","filename":"One.Piece.(2023).S02E05.Wax.On.Wax.Off.2160p.10bit.NF.WEB-DL.DDP5.1.HEVC-Vyndros.mkv"}},
            {"name":"Torrentio\n4k","title":"Arcane.S02.2160p.ENG.ITA.H265-TheBlackKing\nArcane.S02E05.2160p.ENG.ITA.H265-TheBlackKing.mkv\n👤 22 💾 6.55 GB ⚙️ ThePirateBay\n🇬🇧 / 🇮🇹","infoHash":"62933dbdbbf5811b80d06f25d6202c9c04d0e66f","fileIdx":7,"behaviorHints":{"bingeGroup":"torrentio|62933dbdbbf5811b80d06f25d6202c9c04d0e66f","filename":"Arcane.S02E05.2160p.ENG.ITA.H265-TheBlackKing.mkv"}},
            {"name":"Torrentio\n1080p","title":"Arcane.S02.COMPLETE.REPACK.1080p.NF.WEB-DL.DDP5.1.Atmos.H.264-FLUX[TGx]\nArcane.S02E05.Blisters.and.Bedrock.1080p.NF.WEB-DL.DDP5.1.Atmos.H.264-FLUX.mkv\n👤 411 💾 1.61 GB ⚙️ TorrentGalaxy","infoHash":"32a3f11f9cca920f4af99bba725d7ae0bf9e10e9","fileIdx":4,"behaviorHints":{"bingeGroup":"torrentio|32a3f11f9cca920f4af99bba725d7ae0bf9e10e9","filename":"Arcane.S02E05.Blisters.and.Bedrock.1080p.NF.WEB-DL.DDP5.1.Atmos.H.264-FLUX.mkv"}},
            {"name":"Torrentio\n1080p","title":"Arcane.S02E05.1080p.WEB.H264-SuccessfulCrab[TGx]\n👤 123 💾 1.61 GB ⚙️ TorrentGalaxy","infoHash":"5a94aee03c44592a4c71f212e7eca1e3d49b3b38","fileIdx":1,"behaviorHints":{"bingeGroup":"torrentio|1080p|successfulcrab","filename":"arcane.s02e05.1080p.web.h264-successfulcrab.mkv"}},
            {"name":"Torrentio\n1080p","title":"Arcane S02E05 Blisters and Bedrock 1080p NF WEB-DL DDP5 1 Atmos H 264-FLUX[TGx]\n👤 6 💾 1.61 GB ⚙️ TorrentGalaxy","infoHash":"2c85c1539b359266f1f443e07cdeb6f1bc36f9c0","fileIdx":0,"behaviorHints":{"bingeGroup":"torrentio|1080p|FLUX","filename":"Arcane S02E05 Blisters and Bedrock 1080p NF WEB-DL DDP5 1 Atmos H 264-FLUX.mkv"}},
            {"name":"Torrentio\n1080p","title":"Arcane S02E05 1080p x265-ELiTE\n👤 4 💾 484.12 MB ⚙️ EZTV","infoHash":"bb7b1c4a59015020059ba3c80676ef50a9727d93","fileIdx":0,"behaviorHints":{"bingeGroup":"torrentio|1080p|ELiTE","filename":"Arcane S02E05 1080p x265-ELiTE[EZTVx.to].mkv"}},
            {"name":"Torrentio\n1080p","title":"Arcane S02E05 Blisters and Bedrock 1080p NF WEB-DL DD 5 1 Atmos H 264-playWEB\n👤 1 💾 1.61 GB ⚙️ EZTV","infoHash":"911c012e9776eccf6b98f41d20e1228b7f3068c8","fileIdx":0,"behaviorHints":{"bingeGroup":"torrentio|1080p|playWEB","filename":"Arcane S02E05 Blisters and Bedrock 1080p NF WEB-DL DD 5 1 Atmos H 264-playWEB[EZTVx.to].mkv"}}
        ]}""",
        "Torrentio",
        "addon:torrentio",
    )
    private val arcaneS02E05Release = ExpectedRelease("Arcane", originalTitle = "Arcane", season = 2, episode = 5)

    // Plays each try back with [reading]; a kept link reads on at [soloBitsPerSecond], asked before every second.
    private class FakeProbe(
        private val soloBitsPerSecond: Double = 0.0,
        // Seconds the kept link sends nothing at first, as an engine joining a swarm.
        private val silentSeconds: Int = 0,
        private val reading: (LinkProbeTarget) -> LinkReading,
    ) {
        val probed = mutableListOf<LinkProbeTarget>()
        val tryings = mutableListOf<Boolean>()
        val kept = mutableListOf<Keep>()
        var readOnCalls = 0
        var lastHeld = 0L

        suspend fun probe(target: LinkProbeTarget, trying: Boolean, keep: (LinkReading) -> Keep?): LinkReading {
            probed += target
            tryings += trying
            val read = reading(target)
            keep(read)?.let { chosen ->
                kept += chosen
                // A link kept to buffer alone joins its swarm afresh.
                var held = if (trying) read.heldBytes else 0L
                while (true) {
                    readOnCalls++
                    val silent = readOnCalls <= silentSeconds
                    if (!chosen.readOn(held, if (silent) 0.0 else soloBitsPerSecond)) break
                    if (!silent) held += (soloBitsPerSecond / 8).toLong()
                }
                lastHeld = held
            }
            return read
        }
    }

    private fun passing(target: LinkProbeTarget) = read(target, samples(2.0, 2.0, 2.0, 2.0, 2.0, 2.0))

    // Sends at [share] of the bitrate for the whole try.
    private fun slow(target: LinkProbeTarget, share: Double) = read(target, samples(*DoubleArray(14) { share }))

    private fun memory(): LinkMemory {
        var stored: String? = null
        return LinkMemory(load = { stored }, save = { stored = it }, now = { 1_000_000L })
    }

    private fun read(target: LinkProbeTarget, samples: List<LinkProbeSample>) =
        readLinkProbe(target, samples, null, emptyMap(), finished = true)

    private fun samples(vararg megabytesPerSecond: Double) = buildList {
        var total = 0L
        add(LinkProbeSample(1_000, 0, 1))
        megabytesPerSecond.forEach { rate ->
            total += (rate * 1_000_000).toLong()
            add(LinkProbeSample((size + 1) * 1_000L, total, 1))
        }
    }

    // 10 minutes of 1 MB/s video.
    private val short = LinkProbeTarget(
        stream = StreamItem(name = "Torrentio\nshort", addonName = "Torrentio", addonId = "addon:torrentio"),
        infoHash = "e".repeat(40),
        resolution = DebridStreamResolution.P1080,
        sizeBytes = 600_000_000,
        neededBitsPerSecond = 8_000_000.0,
    )

    private fun target(
        id: String,
        resolution: DebridStreamResolution = DebridStreamResolution.P2160,
    ) = LinkProbeTarget(
        stream = StreamItem(name = "Torrentio\n$id", addonName = "Torrentio", addonId = "addon:torrentio"),
        infoHash = id.repeat(40).take(40),
        resolution = resolution,
        sizeBytes = 2_400_000_000,
        neededBitsPerSecond = 8_000_000.0,
    )

    private fun LinkProbeTarget.needing(bitsPerSecond: Double) =
        LinkProbeTarget(stream, infoHash, resolution, sizeBytes, bitsPerSecond)

    private fun torrent(release: String, seeders: Int, gigabytes: Double): StreamItem = StreamItem(
        name = "Torrentio\n" + listOf("2160p" to "4k", "1080p" to "1080p", "720p" to "720p")
            .firstOrNull { (tag, _) -> tag in release }?.second.orEmpty(),
        title = "$release\n👤 $seeders 💾 $gigabytes GB ⚙️ Tracker",
        infoHash = release.hashCode().toUInt().toString(16).padStart(40, '0'),
        addonName = "Torrentio",
        addonId = "addon:torrentio",
        behaviorHints = StreamBehaviorHints(filename = "${release.substringAfterLast('\n')}.mkv"),
    )
}

private const val OnePiece4k = "c1556503b936761b2d548e9de7d553d3b38ff63d"
private const val TheBlackKing4k = "62933dbdbbf5811b80d06f25d6202c9c04d0e66f"
private const val Flux1080p = "32a3f11f9cca920f4af99bba725d7ae0bf9e10e9"
private const val SuccessfulCrab1080p = "5a94aee03c44592a4c71f212e7eca1e3d49b3b38"
