package com.nuvio.app.features.player

import com.nuvio.app.features.debrid.DebridStreamResolution
import com.nuvio.app.features.streams.LinkProbeTarget
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.TryWindowMs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.streams_best_link_no_peers
import nuvio.composeapp.generated.resources.streams_best_link_too_slow

class LinkTriesTest {
    private val uhd = target("a", DebridStreamResolution.P2160)
    private val hd = target("b", DebridStreamResolution.P1080)
    private val sd = target("c", DebridStreamResolution.P720)
    private val window = (TryWindowMs / 1000).toInt()

    @Test
    fun aLinkThatPassesIsKeptAtOnce() {
        val tries = LinkTries(listOf(uhd, hd))

        assertEquals(LinkTryStep.Keep, tries.judgeAfter(uhd, seconds = 5, share = 1.3))
        assertEquals(0, tries.index)
    }

    @Test
    fun aLinkNotYetPassingKeepsItsTryForFifteenSecondsThenTheNextOnePlays() {
        val tries = LinkTries(listOf(uhd, hd, sd))

        assertEquals(LinkTryStep.Wait, tries.judgeAfter(uhd, seconds = window - 1, share = 1.1))
        assertEquals(LinkTryStep.Next(hd), tries.judgeAfter(uhd, seconds = window, share = 1.1))
        assertEquals(1, tries.index)
        assertEquals(listOf(hd, sd), tries.left)
        assertEquals(LinkTryStep.Next(sd), tries.judgeAfter(hd, seconds = window, share = 0.4))
    }

    @Test
    fun aWholePieceCountsOverTheTimeSinceTheStreamWasReady() {
        // 8 Mbit/s needs 10 Mbit/s: a 16 MiB piece at 10 s is 13 Mbit/s and passes; at 14 s, 9.6 Mbit/s does not.
        val inTime = LinkTries(listOf(uhd, hd))
        (1..9).forEach { inTime.read(it * 1_000L, 0) }
        assertEquals(LinkTryStep.Keep, inTime.judge(inTime.read(10_000, 16L shl 20), 11_000))

        val late = LinkTries(listOf(uhd, hd))
        (1..13).forEach { late.read(it * 1_000L, 0) }
        assertEquals(LinkTryStep.Wait, late.judge(late.read(14_000, 16L shl 20), 14_500))
    }

    @Test
    fun theNextLinksRateCountsFromItsOwnStart() {
        val tries = LinkTries(listOf(uhd, hd))
        tries.judgeAfter(uhd, seconds = window, share = 1.1)

        // 16 MiB in its first second: well past what it needs, whatever the link before it read.
        assertEquals(LinkTryStep.Keep, tries.judge(tries.read(1_000, 16L shl 20), 16_000))
    }

    @Test
    fun aStreamThatBrokeOffGivesWayAtOnce() {
        val tries = LinkTries(listOf(uhd, hd))

        assertEquals(LinkTryStep.Next(hd), tries.judgeAfter(uhd, seconds = 3, share = 0.0, failed = true))
    }

    @Test
    fun withNoLinkPassingTheFastestTriedBuffers() {
        val tries = LinkTries(listOf(uhd, hd, sd))
        tries.judgeAfter(uhd, seconds = window, share = 0.5)
        tries.judgeAfter(hd, seconds = window, share = 1.15)

        val step = tries.judgeAfter(sd, seconds = window, share = 1.0)

        assertIs<LinkTryStep.Buffer>(step)
        assertEquals(hd, step.best.target)
    }

    @Test
    fun withNothingSentOrTooSlowToBufferNothingPlays() {
        val silent = LinkTries(listOf(uhd))
        assertEquals(LinkTryStep.GiveUp(Res.string.streams_best_link_no_peers), silent.judgeAfter(uhd, window, 0.0))

        // 1 % of a 40-minute link's bitrate: about 66 hours to hold what it needs.
        val crawling = LinkTries(listOf(uhd))
        assertEquals(LinkTryStep.GiveUp(Res.string.streams_best_link_too_slow), crawling.judgeAfter(uhd, window, 0.01))
    }

    // Judges [seconds] of a try of [target], the current link, reading at [share] of its bitrate from the first second.
    private fun LinkTries.judgeAfter(
        target: LinkProbeTarget,
        seconds: Int,
        share: Double,
        failed: Boolean = false,
    ): LinkTryStep {
        check(current == target)
        val perSecond = (target.neededBitsPerSecond / 8 * share).toLong()
        val reading = (1..seconds).map { read(it * 1_000L, perSecond * it) }.last()
        return judge(reading, seconds * 1_000L, failed)
    }

    // 40 minutes of 8 Mbit/s video.
    private fun target(id: String, resolution: DebridStreamResolution) = LinkProbeTarget(
        stream = StreamItem(name = "Torrentio\n$id", addonName = "Torrentio", addonId = "addon:torrentio"),
        infoHash = id.repeat(40),
        resolution = resolution,
        sizeBytes = 2_400_000_000,
        neededBitsPerSecond = 8_000_000.0,
    )
}
