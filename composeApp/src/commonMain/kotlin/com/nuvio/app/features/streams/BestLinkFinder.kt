package com.nuvio.app.features.streams

import com.nuvio.app.features.debrid.DebridStreamResolution
import kotlin.math.ceil
import kotlin.math.min

/**
 * Tries torrent streams side by side for a few seconds, the way playback reads them, to find one whose swarm
 * keeps up with its bitrate. Each one probed gets an engine of its own that never uploads; the one [probe]'s
 * `keep` picks leaves its pieces for the playback that follows, the others' pieces are deleted.
 */
internal expect object LinkProbe {
    val isAvailable: Boolean
    val style: BestLinkStyle

    suspend fun probe(
        targets: List<LinkProbeTarget>,
        onReadings: (List<LinkReading>) -> Unit,
        keep: (List<LinkReading>) -> LinkReading?,
    ): List<LinkReading>

    /** Seeders and leechers the trackers report now for the torrent streams, by info hash. */
    suspend fun swarmCounts(streams: List<StreamItem>): Map<String, SwarmCount>
}

internal data class SwarmCount(val seeders: Int, val leechers: Int)

internal class LinkProbeTarget(
    val stream: StreamItem,
    val infoHash: String,
    val resolution: DebridStreamResolution,
    val sizeBytes: Long,
    val neededBitsPerSecond: Double,
)

/**
 * One reading of a probe, every second: the bytes read so far from the file's start, who sent them, and how many
 * tracker and DHT answers the engine has had, which tells a dead swarm from no network at all.
 */
internal data class LinkProbeSample(
    val elapsedMs: Long,
    val receivedBytes: Long,
    val deliveringPeers: Int,
    val connectedSeeds: Int,
    val networkReplies: Int,
)

internal enum class LinkVerdict { WAITING, OFFLINE, NO_PEERS, TOO_SLOW, TIGHT, SMOOTH }

internal data class LinkReading(
    val target: LinkProbeTarget,
    val firstByteMs: Long?,
    // Bits per second read from the first byte on, and the lowest fifth of its 3-second stretches.
    val sustainedBitsPerSecond: Double,
    val steadyBitsPerSecond: Double,
    val deliveringPeers: Int,
    val connectedSeeds: Int,
    val pieceBytes: Long?,
    val score: Double,
    // It holds [ProvenBufferSeconds] of video and reads at [ProvenRate] times the bitrate: it can play now.
    val proven: Boolean,
    val verdict: LinkVerdict,
)

/**
 * Rates a probe. A link is proven once it holds [ProvenBufferSeconds] of video and its last 3 seconds ran at
 * [ProvenRate] times the bitrate: on 34 links of 8 titles, the first proven link of a resolution played well every
 * time, a median 5 s into the probe. Until then, the score tells the links apart: the margin is the read rate over
 * the stream's bitrate, the sustained and the steady rate weighed equally and capped at [MarginCap], since more does
 * not play any better. A swarm whose peak is one or two sending peers stalls when one leaves, and big pieces hold
 * the playable buffer back until each one is whole, so both lower it.
 */
internal fun readLinkProbe(
    target: LinkProbeTarget,
    samples: List<LinkProbeSample>,
    pieceBytes: Long?,
    finished: Boolean,
): LinkReading {
    val start = samples.indexOfFirst { it.receivedBytes > 0 }
    if (start < 0) {
        return LinkReading(
            target = target,
            firstByteMs = null,
            sustainedBitsPerSecond = 0.0,
            steadyBitsPerSecond = 0.0,
            deliveringPeers = samples.lastOrNull()?.deliveringPeers ?: 0,
            connectedSeeds = samples.maxOfOrNull { it.connectedSeeds } ?: 0,
            pieceBytes = pieceBytes,
            score = 0.0,
            proven = false,
            verdict = when {
                !finished -> LinkVerdict.WAITING
                samples.none { it.networkReplies > 0 } -> LinkVerdict.OFFLINE
                else -> LinkVerdict.NO_PEERS
            },
        )
    }
    // From the reading before the first byte, when nothing had come yet.
    val measured = samples.subList((start - 1).coerceAtLeast(0), samples.size)
    val origin = if (start == 0) LinkProbeSample(0, 0, 0, 0, 0) else measured.first()
    val sustained = bitsPerSecond(origin, measured.last())
    val stretches = measured.indices.mapNotNull { index ->
        measured.getOrNull(index + SteadyStretchSamples)?.let { end -> bitsPerSecond(measured[index], end) }
    }
    val steady = if (stretches.isEmpty()) sustained else lowerFifth(stretches)
    val delivering = measured.maxOf { it.deliveringPeers }
    val needed = target.neededBitsPerSecond
    val margin = min((sustained + steady) / 2 / needed, MarginCap)
    val score = margin * peerFactor(delivering) * pieceFactor(pieceBytes)
    val last = measured.last()
    val recentStart = measured.lastOrNull { it.elapsedMs <= last.elapsedMs - RecentMs } ?: origin
    val proven = last.receivedBytes * 8 >= ProvenBufferSeconds * needed &&
        bitsPerSecond(recentStart, last) >= ProvenRate * needed
    return LinkReading(
        target = target,
        firstByteMs = samples[start].elapsedMs,
        sustainedBitsPerSecond = sustained,
        steadyBitsPerSecond = steady,
        deliveringPeers = delivering,
        connectedSeeds = samples.maxOf { it.connectedSeeds },
        pieceBytes = pieceBytes,
        score = score,
        proven = proven,
        verdict = when {
            proven || score >= SmoothScore -> LinkVerdict.SMOOTH
            score >= 1.0 -> LinkVerdict.TIGHT
            else -> LinkVerdict.TOO_SLOW
        },
    )
}

/**
 * The first proven link in the list (the ranking's order), else the best score, the earlier one on a tie; none when
 * no stream sent anything.
 */
internal fun bestLink(readings: List<LinkReading>): LinkReading? =
    readings.firstOrNull { it.proven } ?: readings.filter { it.firstByteMs != null }.maxByOrNull { it.score }

/**
 * The streams to probe, a rung per resolution from the highest: the first [perResolution] of each resolution's
 * ranking, as far as they are torrents.
 */
internal fun bestLinkRungs(
    streams: List<StreamItem>,
    runtimeMinutes: Int?,
    perResolution: Int = 3,
): List<List<LinkProbeTarget>> =
    rankStreams(streams, runtimeMinutes)
        .entries
        .sortedByDescending { (resolution, _) -> resolution.value }
        .map { (resolution, ranked) ->
            ranked.mapNotNull { candidate ->
                val infoHash = candidate.stream.p2pInfoHash ?: return@mapNotNull null
                LinkProbeTarget(candidate.stream, infoHash, resolution, candidate.size, candidate.bitsPerSecond)
            }.take(perResolution)
        }
        .filter { it.isNotEmpty() }

/** How many bytes a probe needs at most: reading faster than [MarginCap] times the bitrate tells nothing more. */
internal fun LinkProbeTarget.probeBudgetBytes(windowMs: Long): Long =
    (neededBitsPerSecond / 8 * MarginCap * windowMs / 1000).toLong()

internal const val SmoothScore = 1.5
internal const val MarginCap = 3.0
internal const val ProvenBufferSeconds = 10
internal const val ProvenRate = 1.5
private const val RecentMs = 3_000L
private const val SteadyStretchSamples = 3

private fun bitsPerSecond(from: LinkProbeSample, to: LinkProbeSample): Double {
    val seconds = (to.elapsedMs - from.elapsedMs) / 1000.0
    return if (seconds <= 0) 0.0 else (to.receivedBytes - from.receivedBytes) * 8 / seconds
}

private fun lowerFifth(values: List<Double>): Double = values.sorted()[(ceil(values.size * 0.2).toInt() - 1).coerceAtLeast(0)]

private fun peerFactor(deliveringPeers: Int): Double = when {
    deliveringPeers <= 1 -> 0.5
    deliveringPeers == 2 -> 0.8
    else -> 1.0
}

private fun pieceFactor(pieceBytes: Long?): Double = when {
    pieceBytes == null -> 1.0
    pieceBytes >= 16L shl 20 -> 0.8
    pieceBytes >= 8L shl 20 -> 0.9
    else -> 1.0
}
