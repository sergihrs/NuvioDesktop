package com.nuvio.app.features.streams

import com.nuvio.app.features.debrid.DebridStreamResolution
import kotlin.math.ceil
import kotlin.math.min

/**
 * Tries torrent streams side by side for [ProbeWindowMs], the way playback reads them, to find one whose swarm keeps
 * up with its bitrate. Each one probed gets an engine of its own that never uploads; the one [probe]'s `keep` picks
 * leaves its pieces for the playback that follows (after reading on for [prebufferSeconds] of video, when asked, and
 * kept aside until [adoptPrepared] hands them over), the others' pieces are deleted.
 */
internal expect object LinkProbe {
    val isAvailable: Boolean

    suspend fun probe(
        targets: List<LinkProbeTarget>,
        onReadings: (List<LinkReading>) -> Unit,
        keep: (List<LinkReading>) -> LinkReading?,
        prebufferSeconds: Int = 0,
    ): List<LinkReading>

    /** Hands the pieces a probe pre-buffered for this torrent to the playback that starts it next. */
    suspend fun adoptPrepared(infoHash: String): Boolean

    fun loadMemory(): String?

    fun saveMemory(payload: String)
}

internal class LinkProbeTarget(
    val stream: StreamItem,
    val infoHash: String,
    val resolution: DebridStreamResolution,
    val sizeBytes: Long,
    val neededBitsPerSecond: Double,
    // Its name points at something else than what the list is for.
    val doubtful: Boolean = false,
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
    val elapsedMs: Long,
    val firstByteMs: Long?,
    // Bits per second read from the first byte on, and the lowest fifth of its 3-second stretches.
    val sustainedBitsPerSecond: Double,
    val steadyBitsPerSecond: Double,
    val deliveringPeers: Int,
    val connectedSeeds: Int,
    val pieceBytes: Long?,
    // The episodes the torrent holds a file for, once its file list is known.
    val episodeFiles: Map<EpisodeKey, EpisodeFile>,
    val score: Double,
    // It holds [PassBufferSeconds] of video and read at least as fast as the bitrate: it can play.
    val passes: Boolean,
    val verdict: LinkVerdict,
)

/**
 * Rates a probe. A link passes once it holds [PassBufferSeconds] of video and its sustained rate reaches the bitrate:
 * replayed over the 88 resolutions of 53 titles probed three links at a time, the best passing link at 10 s played
 * in every case alone, while three links racing each saw a median of only a quarter of their own rate. The score
 * tells the links apart: the margin is the read rate over the stream's bitrate, the sustained and the steady rate
 * weighed equally and capped at [MarginCap], since more does not play any better. A swarm whose peak is one or two
 * sending peers stalls when one leaves, and big pieces hold the playable buffer back until each one is whole, so both
 * lower it.
 */
internal fun readLinkProbe(
    target: LinkProbeTarget,
    samples: List<LinkProbeSample>,
    pieceBytes: Long?,
    episodeFiles: Map<EpisodeKey, EpisodeFile>,
    finished: Boolean,
): LinkReading {
    val elapsedMs = samples.lastOrNull()?.elapsedMs ?: 0L
    val start = samples.indexOfFirst { it.receivedBytes > 0 }
    if (start < 0) {
        return LinkReading(
            target = target,
            elapsedMs = elapsedMs,
            firstByteMs = null,
            sustainedBitsPerSecond = 0.0,
            steadyBitsPerSecond = 0.0,
            deliveringPeers = samples.lastOrNull()?.deliveringPeers ?: 0,
            connectedSeeds = samples.maxOfOrNull { it.connectedSeeds } ?: 0,
            pieceBytes = pieceBytes,
            episodeFiles = episodeFiles,
            score = 0.0,
            passes = false,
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
    val passes = measured.last().receivedBytes * 8 >= PassBufferSeconds * needed && sustained >= needed
    return LinkReading(
        target = target,
        elapsedMs = elapsedMs,
        firstByteMs = samples[start].elapsedMs,
        sustainedBitsPerSecond = sustained,
        steadyBitsPerSecond = steady,
        deliveringPeers = delivering,
        connectedSeeds = samples.maxOf { it.connectedSeeds },
        pieceBytes = pieceBytes,
        episodeFiles = episodeFiles,
        score = score,
        passes = passes,
        verdict = when {
            passes && score >= SmoothScore -> LinkVerdict.SMOOTH
            passes -> LinkVerdict.TIGHT
            else -> LinkVerdict.TOO_SLOW
        },
    )
}

/** The best link of readings, the earlier one (the ranking's order) on a tie; none when none sent anything. */
internal fun bestLink(readings: List<LinkReading>): LinkReading? =
    readings.filter { it.firstByteMs != null }.maxByOrNull { it.score }

/**
 * The link a race picks: the best passing one of the highest resolution any link passed at, since a proven lower
 * resolution beats an unproven higher one; a doubtful one only in a race of doubtful links. When it plays smoothly
 * and a link that holds later episodes of [episode] plays smoothly too, that one, so the next episode needs no
 * search.
 */
internal fun pickPassing(readings: List<LinkReading>, episode: EpisodeKey?): LinkReading? {
    val passing = trustedFirst(readings).filter { it.passes }
    val resolution = passing.maxOfOrNull { it.target.resolution.value } ?: return null
    val atBest = passing.filter { it.target.resolution.value == resolution }
    val best = bestLink(atBest) ?: return null
    if (episode == null || best.score < SmoothScore) return best
    val packs = atBest.filter { reading -> reading.score >= SmoothScore && reading.episodeFiles.keys.any { it > episode } }
    return bestLink(packs) ?: best
}

/** What a finder ends with. */
internal sealed interface FinderOutcome {
    // [reading] passed, or none did and it is the best that sent anything ([slow]); it may be [farBelow] its bitrate.
    data class Found(val reading: LinkReading, val slow: Boolean, val farBelow: Boolean) : FinderOutcome

    // Proven a short while ago: plays without a race.
    data class Remembered(val target: LinkProbeTarget) : FinderOutcome

    data object Offline : FinderOutcome

    data object NothingSent : FinderOutcome
}

/**
 * Finds the link to play: one of the highest resolution remembered as proven (when [trustMemory]), else races the
 * best ranked links of the highest resolution (joined by the next one's best two when it has fewer than [RaceSize]),
 * and the next resolution's when none passes, at most [MaxRaces] times. With no link passing, the best that sent
 * anything: it still played alone in 15 of the 19 such cases of the overnight replay, once it no longer shared the
 * line.
 */
internal suspend fun findBestLink(
    rungs: List<List<LinkProbeTarget>>,
    memory: LinkMemory,
    episode: EpisodeKey?,
    // The running race's readings, every second.
    onReadings: (List<LinkReading>) -> Unit,
    trustMemory: Boolean = true,
    prebufferSeconds: Int = 0,
    probe: suspend (
        targets: List<LinkProbeTarget>,
        onReadings: (List<LinkReading>) -> Unit,
        keep: (List<LinkReading>) -> LinkReading?,
        prebufferSeconds: Int,
    ) -> List<LinkReading> = LinkProbe::probe,
): FinderOutcome {
    fun remembered(targets: List<LinkProbeTarget>): FinderOutcome? =
        targets.firstOrNull { trustMemory && memory.isProven(it.infoHash) }?.let(FinderOutcome::Remembered)

    remembered(rungs.firstOrNull().orEmpty())?.let { return it }
    val all = mutableListOf<LinkReading>()
    val probed = HashSet<String>()
    repeat(MaxRaces) {
        val race = nextRace(rungs, probed)
        if (race.isEmpty()) return@repeat
        probed += race.map { it.infoHash }
        var outcome: FinderOutcome? = null
        val readings = probe(
            race,
            onReadings,
            { readings ->
                pickPassing(readings, episode)?.also { picked ->
                    outcome = FinderOutcome.Found(picked, slow = false, farBelow = false)
                }
            },
            prebufferSeconds,
        )
        all += readings
        memory.remember(readings)
        outcome?.let { return it }
        if (readings.all { it.verdict == LinkVerdict.OFFLINE }) return FinderOutcome.Offline
        remembered(rungs.drop(1).flatten())?.let { return it }
    }
    val fallback = bestLink(trustedFirst(all)) ?: return FinderOutcome.NothingSent
    val estimatedAlone = fallback.sustainedBitsPerSecond / RaceShare
    return FinderOutcome.Found(fallback, slow = true, farBelow = estimatedAlone < fallback.target.neededBitsPerSecond)
}

/** The readings of links whose name fits, unless all are doubtful. */
private fun trustedFirst(readings: List<LinkReading>): List<LinkReading> =
    readings.filterNot { it.target.doubtful }.ifEmpty { readings }

/**
 * The next race: the best [RaceSize] links of the highest resolution not raced yet, joined by the next resolution's
 * best two when it has fewer, so a resolution with one or two links still leaves a fallback measured alongside.
 */
internal fun nextRace(rungs: List<List<LinkProbeTarget>>, probed: Set<String>): List<LinkProbeTarget> {
    val open = rungs.map { rung -> rung.filter { it.infoHash !in probed } }.filter { it.isNotEmpty() }
    val top = open.firstOrNull()?.take(RaceSize) ?: return emptyList()
    if (top.size >= RaceSize) return top
    return top + open.getOrNull(1).orEmpty().take(FallbackRaceSize)
}

/**
 * The streams worth racing, a rung per resolution from the highest: each resolution's ranking, as far as they are
 * torrents not found dead a short while ago.
 */
internal fun bestLinkRungs(
    streams: List<StreamItem>,
    runtimeMinutes: Int?,
    expected: ExpectedRelease?,
    memory: LinkMemory,
): List<List<LinkProbeTarget>> =
    rankStreams(streams, runtimeMinutes, expected, memory::pieceBytes)
        .entries
        .sortedByDescending { (resolution, _) -> resolution.value }
        .map { (resolution, ranked) ->
            ranked.mapNotNull { candidate ->
                val infoHash = candidate.stream.p2pInfoHash?.takeUnless(memory::isDead) ?: return@mapNotNull null
                LinkProbeTarget(
                    stream = candidate.stream,
                    infoHash = infoHash,
                    resolution = resolution,
                    sizeBytes = candidate.size,
                    neededBitsPerSecond = candidate.bitsPerSecond,
                    doubtful = candidate.doubtful,
                )
            }
        }
        .filter { it.isNotEmpty() }

/** How many bytes a probe needs at most: reading faster than [MarginCap] times the bitrate tells nothing more. */
internal fun LinkProbeTarget.probeBudgetBytes(windowMs: Long): Long =
    (neededBitsPerSecond / 8 * MarginCap * windowMs / 1000).toLong()

/** The bytes of [seconds] of this stream's video. */
internal fun LinkProbeTarget.videoBytes(seconds: Int): Long = (neededBitsPerSecond / 8 * seconds).toLong()

/**
 * How long every race runs. It decides from the whole window, not from a fast first second: on the overnight probes,
 * 10 s picked a link that played for every title, while the first link proven picked faster but less surely.
 */
internal const val ProbeWindowMs = 10_000L

// Racing links share the line: three probes at once each saw a median of a quarter of their own rate (p25 10 %,
// p75 48 %, 2026-11-16). A race rate is only compared with the others', never shown as a link's own speed.
internal const val RaceShare = 0.25

private const val RaceSize = 3
private const val FallbackRaceSize = 2
private const val MaxRaces = 2
private const val SmoothScore = 1.5
internal const val MarginCap = 3.0
private const val PassBufferSeconds = 5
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
    pieceBytes >= BigPieceBytes -> 0.9
    else -> 1.0
}
