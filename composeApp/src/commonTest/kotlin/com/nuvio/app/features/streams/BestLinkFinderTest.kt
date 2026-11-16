package com.nuvio.app.features.streams

import com.nuvio.app.features.debrid.DebridStreamResolution
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BestLinkFinderTest {
    // 8 Mbit/s = 1 MB/s.
    private val target = LinkProbeTarget(
        stream = StreamItem(name = "Torrentio\n4k", addonName = "Torrentio", addonId = "addon:torrentio"),
        infoHash = "a".repeat(40),
        resolution = DebridStreamResolution.P2160,
        sizeBytes = 2_400_000_000,
        neededBitsPerSecond = 8_000_000.0,
    )

    private fun samples(vararg megabytesPerSecond: Double, peers: Int = 4, firstSecondEmpty: Boolean = true) =
        buildList {
            var total = 0L
            if (firstSecondEmpty) add(LinkProbeSample(1_000, 0, 0, 0, 1))
            megabytesPerSecond.forEach { rate ->
                total += (rate * 1_000_000).toLong()
                add(LinkProbeSample((size + 1) * 1_000L, total, peers, peers, 1))
            }
        }

    @Test
    fun aSteadySwarmTwiceAsFastAsTheBitrateIsSmooth() {
        val reading = readLinkProbe(target, samples(2.0, 2.0, 2.0, 2.0, 2.0, 2.0), pieceBytes = 4L shl 20, finished = true)

        assertEquals(2_000L, reading.firstByteMs)
        assertEquals(16_000_000.0, reading.sustainedBitsPerSecond, 1.0)
        assertEquals(2.0, reading.score, 0.01)
        assertEquals(LinkVerdict.SMOOTH, reading.verdict)
    }

    @Test
    fun burstsWithTheSameAverageScoreLowerThanASteadyRate() {
        val bursty = readLinkProbe(target, samples(5.0, 0.0, 0.0, 0.0, 5.0, 0.0, 0.0, 0.0), null, finished = true)
        val steady = readLinkProbe(target, samples(1.25, 1.25, 1.25, 1.25, 1.25, 1.25, 1.25, 1.25), null, finished = true)

        assertEquals(steady.sustainedBitsPerSecond, bursty.sustainedBitsPerSecond, 1.0)
        assertTrue(bursty.score < steady.score)
        assertEquals(LinkVerdict.TOO_SLOW, bursty.verdict)
    }

    @Test
    fun aSingleSendingPeerAndBigPiecesLowerTheScore() {
        val many = readLinkProbe(target, samples(2.0, 2.0, 2.0, 2.0), pieceBytes = 1L shl 20, finished = true)
        val one = readLinkProbe(target, samples(2.0, 2.0, 2.0, 2.0, peers = 1), pieceBytes = 16L shl 20, finished = true)

        assertEquals(2.0, many.score, 0.01)
        assertEquals(2.0 * 0.5 * 0.8, one.score, 0.01)
        assertEquals(LinkVerdict.TOO_SLOW, one.verdict)
    }

    @Test
    fun theMarginStopsCountingAtTheCap() {
        val reading = readLinkProbe(target, samples(20.0, 20.0, 20.0, 20.0), null, finished = true)

        assertEquals(MarginCap, reading.score, 0.01)
    }

    @Test
    fun aSwarmThatSentNothingHasNoPeersOnceTheProbeEnds() {
        val silent = List(5) { LinkProbeSample((it + 1) * 1_000L, 0, 0, 0, networkReplies = 3) }

        assertEquals(LinkVerdict.WAITING, readLinkProbe(target, silent, null, finished = false).verdict)
        val reading = readLinkProbe(target, silent, null, finished = true)
        assertEquals(LinkVerdict.NO_PEERS, reading.verdict)
        assertNull(bestLink(listOf(reading)))
    }

    @Test
    fun withoutAnyTrackerOrDhtAnswerTheProbeIsOffline() {
        val cutOff = List(8) { LinkProbeSample((it + 1) * 1_000L, 0, 0, 0, networkReplies = 0) }

        assertEquals(LinkVerdict.OFFLINE, readLinkProbe(target, cutOff, null, finished = true).verdict)
    }

    @Test
    fun theBestLinkIsTheHighestScoreAndTheEarlierOneOnATie() {
        val first = readLinkProbe(target, samples(20.0, 20.0, 20.0), null, finished = true)
        val second = readLinkProbe(target, samples(30.0, 30.0, 30.0), null, finished = true)
        val slow = readLinkProbe(target, samples(0.5, 0.5, 0.5), null, finished = true)

        assertEquals(first, bestLink(listOf(slow, first, second)))
    }

    @Test
    fun aLinkThatHoldsTenSecondsAndKeepsUpIsProvenAndBeatsAHigherScoreNotYetProven() {
        val proven = readLinkProbe(target, samples(1.6, 1.6, 1.6, 1.6, 1.6, 1.6, 1.6, 1.6), null, finished = false)
        val fastButShort = readLinkProbe(target, samples(3.0, 3.0, 3.0), null, finished = false)

        assertTrue(proven.proven)
        assertEquals(LinkVerdict.SMOOTH, proven.verdict)
        assertTrue(!fastButShort.proven && fastButShort.score > proven.score)
        assertEquals(proven, bestLink(listOf(fastButShort, proven)))
    }

    @Test
    fun rungsGoFromTheHighestResolutionAndKeepTheRankingsOrder() {
        val streams = listOf(
            torrent("Movie.2024.1080p.WEB-DL.x265-AAA", seeders = 300, gigabytes = 1.0),
            torrent("Movie.2024.2160p.WEB-DL.x265-BBB", seeders = 200, gigabytes = 6.0),
            torrent("Movie.2024.1080p.WEB-DL.x265-CCC", seeders = 250, gigabytes = 1.6),
            torrent("Movie.2024.2160p.WEB-DL.x265-DDD", seeders = 220, gigabytes = 4.5),
        )

        val rungs = bestLinkRungs(streams, runtimeMinutes = 50, perResolution = 3)

        assertEquals(listOf(DebridStreamResolution.P2160, DebridStreamResolution.P1080), rungs.map { it.first().resolution })
        assertEquals(listOf(streams[3], streams[1]), rungs[0].map { it.stream })
        assertEquals(listOf(streams[0], streams[2]), rungs[1].map { it.stream })
        assertEquals(4.5 * (1L shl 30) * 8 / 3000, rungs[0][0].neededBitsPerSecond, 1.0)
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
