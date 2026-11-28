package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import co.touchlab.kermit.Logger
import com.nuvio.app.features.p2p.P2pStreamingEngine
import com.nuvio.app.features.p2p.P2pStreamingState
import com.nuvio.app.features.p2p.formatP2pSpeed
import com.nuvio.app.features.streams.BufferProgress
import com.nuvio.app.features.streams.LinkProbe
import com.nuvio.app.features.streams.LinkProbeSample
import com.nuvio.app.features.streams.LinkProbeTarget
import com.nuvio.app.features.streams.LinkReading
import com.nuvio.app.features.streams.NoStallBuffer
import com.nuvio.app.features.streams.linkBufferingStatus
import com.nuvio.app.features.streams.linkMemory
import com.nuvio.app.features.streams.noPeerYet
import com.nuvio.app.features.streams.quickestToBuffer
import com.nuvio.app.features.streams.readLinkProbe
import com.nuvio.app.features.streams.tooSlowToBuffer
import com.nuvio.app.features.streams.triesOn
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.player_link_try
import nuvio.composeapp.generated.resources.streams_best_link_no_peers
import nuvio.composeapp.generated.resources.streams_best_link_too_slow
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

/**
 * The links a playback was started with, best first. The first one plays at once and its own loading is its try; one
 * that has not passed when its try ends ([triesOn]) gives way, in place, to the next. With none passing, the one tried
 * that would be ready soonest buffers until it plays without a stall.
 */
internal class LinkTries(val queue: List<LinkProbeTarget>) {
    var index by mutableIntStateOf(0)
        private set
    // The link buffering, once none passed, and how far it is.
    var buffering by mutableStateOf<LinkProbeTarget?>(null)
    var bufferProgress by mutableStateOf<BufferProgress?>(null)
    private val tried = mutableListOf<LinkReading>()
    // The current link's readings since its stream was ready.
    private val samples = mutableListOf(Ready)
    val current: LinkProbeTarget get() = queue[index]

    /**
     * Reads the current link: [bytes] of its file held [sinceReadyMs] after its stream was ready. The readiness is the
     * only reading without bytes, so the rate counts from it and not from the first byte: verified bytes come in whole
     * pieces, and a 16 MiB piece that took ten seconds would otherwise read as one second's worth.
     */
    fun read(sinceReadyMs: Long, bytes: Long): LinkReading {
        if (bytes > 0) samples += LinkProbeSample(sinceReadyMs, bytes, 0)
        return readLinkProbe(current, samples, null, emptyMap(), finished = false)
    }

    /** The links still to try, the current one first. */
    val left: List<LinkProbeTarget> get() = queue.drop(index)

    /**
     * What follows a reading of the current link [elapsedMs] into its try; [failed] when its stream broke off or it
     * has had no peer for too long ([noPeerYet]).
     */
    fun judge(reading: LinkReading, elapsedMs: Long, failed: Boolean = false): LinkTryStep {
        if (reading.passes) return LinkTryStep.Keep
        if (!failed && reading.triesOn(elapsedMs)) return LinkTryStep.Wait
        tried += reading
        if (index + 1 < queue.size) {
            index++
            samples.clear()
            samples += Ready
            return LinkTryStep.Next(current)
        }
        val best = quickestToBuffer(tried) ?: return LinkTryStep.GiveUp(Res.string.streams_best_link_no_peers)
        if (tooSlowToBuffer(best)) return LinkTryStep.GiveUp(Res.string.streams_best_link_too_slow)
        return LinkTryStep.Buffer(best)
    }
}

internal sealed interface LinkTryStep {
    data object Wait : LinkTryStep

    data object Keep : LinkTryStep

    data class Next(val target: LinkProbeTarget) : LinkTryStep

    // None passed: [best], the link tried that would be ready soonest, buffers for no stall.
    data class Buffer(val best: LinkReading) : LinkTryStep

    data class GiveUp(val reason: StringResource) : LinkTryStep
}

@Composable
internal fun PlayerScreenRuntime.BindLinkTryEffects() {
    LaunchedEffect(linkTries, linkTries?.index) {
        val tries = linkTries ?: return@LaunchedEffect
        tryLink(tries)
    }
}

/** Whether the stream of [infoHash] is held back from the player while it buffers. */
internal fun PlayerScreenRuntime.holdsForBuffering(infoHash: String): Boolean =
    linkTries?.buffering?.infoHash == infoHash

/**
 * Reads the playing link every second: the bytes of its file verified on disk, or those the player read when more.
 * The player's reads alone undersell a swarm (they stall on a head piece not yet whole and on the file's index at its
 * end), and the engine's download counter also counts a link given up a moment ago, whose pieces still arrive. It is
 * kept once it passes; another source or episode taking over ends the tries.
 */
private suspend fun PlayerScreenRuntime.tryLink(tries: LinkTries) {
    val target = tries.current
    val position = "link ${tries.index + 1} of ${tries.queue.size} " +
        "(${target.resolution.label} ${target.infoHash.take(12)})"
    val start = TimeSource.Monotonic.markNow()
    var ready: TimeSource.Monotonic.ValueTimeMark? = null
    while (true) {
        delay(SampleIntervalMs)
        if (activeTorrentInfoHash != target.infoHash) {
            linkTries = null
            return
        }
        val state = P2pStreamingEngine.state.value
        val reading = if (state is P2pStreamingState.Streaming) {
            val since = ready ?: TimeSource.Monotonic.markNow().also { ready = it }
            tries.read(since.elapsedNow().inWholeMilliseconds, maxOf(state.verifiedBytes, state.deliveredBytes))
        } else {
            tries.read(0, 0)
        }
        val elapsedMs = start.elapsedNow().inWholeMilliseconds
        val peers = when (state) {
            is P2pStreamingState.Connecting -> state.peers
            is P2pStreamingState.Streaming -> state.peers
            else -> 0
        }
        val failed = state is P2pStreamingState.Error || noPeerYet(reading.heldBytes, peers, elapsedMs)
        val step = tries.judge(reading, elapsedMs, failed)
        if (step != LinkTryStep.Wait) {
            log.i {
                "${step::class.simpleName} after $position for ${elapsedMs / 1000} s: " +
                    "${reading.heldBytes shr 20} MiB at ${reading.bitsPerSecond.toLong() / 1000} kbit/s, " +
                    "recently ${reading.recentBitsPerSecond.toLong() / 1000}, " +
                    "needs ${target.neededBitsPerSecond.toLong() / 1000}, $peers peers"
            }
        }
        when (step) {
            LinkTryStep.Wait -> continue
            LinkTryStep.Keep -> {
                linkMemory.prove(target.infoHash)
                if (activeSeasonNumber != null && activeEpisodeNumber != null) {
                    linkMemory.rememberPack(parentMetaId, target, LinkProbe.episodeFiles(target.infoHash))
                }
                // Last: it ends this effect.
                linkTries = null
            }
            is LinkTryStep.Next -> switchToLinkTry(step.target)
            is LinkTryStep.Buffer -> bufferBestTried(tries, step.best.target)
            is LinkTryStep.GiveUp -> failLinkTries(step.reason)
        }
        return
    }
}

/** Plays [target] in place of the link tried, from where playback stands or was to start. */
private fun PlayerScreenRuntime.switchToLinkTry(target: LinkProbeTarget) {
    val started = initialLoadCompleted
    val startMs = activeInitialPositionMs
    val startFraction = activeInitialProgressFraction
    switchToP2pSourceStream(target.stream)
    if (!started) {
        activeInitialPositionMs = startMs
        activeInitialProgressFraction = startFraction
    }
}

/**
 * [target], the link tried that would be ready soonest, buffers held back from the player until it plays without a
 * stall.
 */
private suspend fun PlayerScreenRuntime.bufferBestTried(tries: LinkTries, target: LinkProbeTarget) {
    log.i { "Buffering ${target.resolution.label} ${target.infoHash.take(12)}, the link tried that is ready soonest" }
    tries.buffering = target
    switchToLinkTry(target)
    // The same link again restarts its stream, now held back.
    p2pStreamRestarts++
    val streaming = P2pStreamingEngine.state.first {
        it is P2pStreamingState.Streaming || it is P2pStreamingState.Error
    } as? P2pStreamingState.Streaming ?: return failLinkTries(Res.string.streams_best_link_no_peers)
    val buffer = NoStallBuffer(target, prebufferSeconds = 0, onBuffering = { tries.bufferProgress = it }) { false }
    val fromByte = activeInitialProgressFraction?.let { (it * target.sizeBytes).toLong() }
        ?: (activeInitialPositionMs / 1000.0 * target.neededBitsPerSecond / 8).toLong()
    LinkProbe.readAhead(streaming.localUrl, fromByte) { held, rate ->
        activeTorrentInfoHash == target.infoHash && buffer.readOn(held, rate)
    }
    if (activeTorrentInfoHash != target.infoHash) {
        linkTries = null
        return
    }
    if (buffer.tooSlow) return failLinkTries(Res.string.streams_best_link_too_slow)
    p2pResolvedSourceUrl = streaming.localUrl
    linkTries = null
}

/**
 * Ends the tries with [reason] on the player's error screen, as a torrent that fails to stream does: the link stays the
 * player's source, so its sources panel still opens for it, but nothing streams.
 */
private suspend fun PlayerScreenRuntime.failLinkTries(reason: StringResource) {
    log.i { "No link to play: ${reason.key}" }
    val message = getString(reason)
    P2pStreamingEngine.stopStream()
    p2pResolvedSourceUrl = null
    playerController = null
    playerControllerSourceUrl = null
    playbackSnapshot = PlayerPlaybackSnapshot()
    errorMessage = message
    controlsVisible = !playerControlsLocked
    initialLoadCompleted = true
    linkTries = null
}

/** Which link is being tried (its place, resolution and file name), or how far the one buffering is. */
@Composable
internal fun PlayerScreenRuntime.linkTryStatus(): String? {
    val tries = linkTries ?: return null
    tries.bufferProgress?.let { return linkBufferingStatus(it) }
    if (tries.buffering != null) return null
    val target = tries.current
    val name = (target.stream.behaviorHints.filename ?: target.stream.title?.lineSequence()?.firstOrNull()).orEmpty()
    return stringResource(
        Res.string.player_link_try,
        tries.index + 1,
        tries.queue.size,
        target.resolution.label,
        if (name.length > MaxNameChars) name.take(MaxNameChars - 1) + "…" else name,
    )
}

/** The speed the link being tried needs to keep up, as the loading line shows speeds; null when none is tried. */
internal fun PlayerScreenRuntime.linkTryNeededSpeed(): String? = linkTries
    ?.takeIf { it.buffering == null }
    ?.current
    ?.let { formatP2pSpeed((it.neededBitsPerSecond / 8).toLong()) }

// Keeps the link's line to one line of the loading screen (620 px of 13 px text on desktop), so its torrent stats stay
// on the second.
private const val MaxNameChars = 52

private val Ready = LinkProbeSample(0, 0, 0)

private val log = Logger.withTag("LinkTries")

private const val SampleIntervalMs = 1_000L
