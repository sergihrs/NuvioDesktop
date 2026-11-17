package com.nuvio.app.features.streams

import com.nuvio.app.features.debrid.DebridStreamResolution
import kotlin.math.ceil

/**
 * Tries torrent streams side by side for a window, the way playback reads them, to find one whose swarm keeps up
 * with its bitrate. Each one probed gets an engine of its own that never uploads. The link [probe]'s `keep` picks
 * reads on as its [Keep] says and leaves its pieces for the playback that follows (kept aside until [adoptPrepared]
 * hands them over, when parked); the others' pieces are deleted.
 */
internal expect object LinkProbe {
    val isAvailable: Boolean

    /**
     * Probes [targets] for [windowMs]; [aheadSeconds] of video the kept link will hold before it plays count
     * towards its pass bar.
     */
    suspend fun probe(
        targets: List<LinkProbeTarget>,
        windowMs: Long,
        aheadSeconds: Int,
        onReadings: (List<LinkReading>) -> Unit,
        keep: (List<LinkReading>) -> Keep?,
    ): List<LinkReading>

    /** Hands the pieces a probe parked for this torrent to the playback that starts it next. */
    suspend fun adoptPrepared(infoHash: String): Boolean

    fun loadMemory(): String?

    fun saveMemory(payload: String)
}

/**
 * The link a probe keeps after its window. It reads on while [readOn] says so, asked every second with the bytes it
 * holds and its rate since its first byte; then its pieces go to the stream cache, or wait for
 * [LinkProbe.adoptPrepared] when [park]ed.
 */
internal class Keep(
    val reading: LinkReading,
    val park: Boolean,
    val readOn: (heldBytes: Long, bitsPerSecond: Double) -> Boolean,
)

internal class LinkProbeTarget(
    val stream: StreamItem,
    val infoHash: String,
    val resolution: DebridStreamResolution,
    val sizeBytes: Long,
    val neededBitsPerSecond: Double,
    // Its name points at something else than what the list is for.
    val doubtful: Boolean = false,
) {
    /** The video's length, from its size and bitrate; none when the bitrate is unknown. */
    val runtimeSeconds: Double
        get() = if (neededBitsPerSecond > 0) sizeBytes * 8 / neededBitsPerSecond else 0.0
}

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
    // Bits per second read from the first byte on: the rate shown and compared.
    val bitsPerSecond: Double,
    val heldBytes: Long,
    val deliveringPeers: Int,
    val connectedSeeds: Int,
    val pieceBytes: Long?,
    // The episodes the torrent holds a file for, once its file list is known.
    val episodeFiles: Map<EpisodeKey, EpisodeFile>,
    // It holds [PassBufferSeconds] of video and reads fast enough to play to the end without a stall.
    val passes: Boolean,
    val verdict: LinkVerdict,
)

/**
 * Rates a probe. A link passes once it holds [PassBufferSeconds] of video and reads at least at the no-stall share
 * of its bitrate ([noStallShare]) for what it holds, or for [aheadSeconds] when it will read that far ahead before
 * playing. The race rate needs no margin of its own: links racing share the line, and of 180 probed links, 96 % then
 * read faster alone over the next 35 s (p05 1.06× the race rate, median 5.7×).
 */
internal fun readLinkProbe(
    target: LinkProbeTarget,
    samples: List<LinkProbeSample>,
    pieceBytes: Long?,
    episodeFiles: Map<EpisodeKey, EpisodeFile>,
    finished: Boolean,
    aheadSeconds: Int = 0,
): LinkReading {
    val elapsedMs = samples.lastOrNull()?.elapsedMs ?: 0L
    val start = samples.indexOfFirst { it.receivedBytes > 0 }
    if (start < 0) {
        return LinkReading(
            target = target,
            elapsedMs = elapsedMs,
            firstByteMs = null,
            bitsPerSecond = 0.0,
            heldBytes = 0,
            deliveringPeers = samples.lastOrNull()?.deliveringPeers ?: 0,
            connectedSeeds = samples.maxOfOrNull { it.connectedSeeds } ?: 0,
            pieceBytes = pieceBytes,
            episodeFiles = episodeFiles,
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
    val last = measured.last()
    val rate = bitsPerSecond(origin, last)
    val needed = target.neededBitsPerSecond
    val heldSeconds = maxOf(last.receivedBytes * 8 / needed, aheadSeconds.toDouble())
    val passes = last.receivedBytes >= target.videoBytes(PassBufferSeconds) &&
        rate >= needed * noStallShare(heldSeconds, target.runtimeSeconds)
    return LinkReading(
        target = target,
        elapsedMs = elapsedMs,
        firstByteMs = samples[start].elapsedMs,
        bitsPerSecond = rate,
        heldBytes = last.receivedBytes,
        deliveringPeers = measured.maxOf { it.deliveringPeers },
        connectedSeeds = samples.maxOf { it.connectedSeeds },
        pieceBytes = pieceBytes,
        episodeFiles = episodeFiles,
        passes = passes,
        verdict = when {
            passes && rate >= SmoothShare * needed -> LinkVerdict.SMOOTH
            passes -> LinkVerdict.TIGHT
            else -> LinkVerdict.TOO_SLOW
        },
    )
}

/**
 * The share of the bitrate a steady read must reach so that playback, starting with [heldSeconds] of video in hand,
 * never runs dry before the end of [runtimeSeconds]: the deficit grows until the end, where it must not pass what was
 * held, so rate ÷ bitrate ≥ 1 − held ÷ runtime. The full bitrate when the runtime is unknown.
 */
internal fun noStallShare(heldSeconds: Double, runtimeSeconds: Double): Double =
    if (runtimeSeconds <= 0) 1.0 else (1 - heldSeconds / runtimeSeconds).coerceIn(0.0, 1.0)

/**
 * The bytes to hold before playing at [bitsPerSecond] without a stall, the rate cut to [BufferRateMargin] of itself:
 * a link's own rate later in a playback fell below its first 20 s in 10 % of 180 solo reads, to 0.78× at the p05.
 */
internal fun LinkProbeTarget.noStallBytes(bitsPerSecond: Double): Long {
    val share = if (neededBitsPerSecond > 0) bitsPerSecond * BufferRateMargin / neededBitsPerSecond else 0.0
    val heldSeconds = runtimeSeconds * (1 - share).coerceIn(0.0, 1.0)
    return maxOf(videoBytes(PassBufferSeconds), ceil(heldSeconds * neededBitsPerSecond / 8).toLong())
}

/** The fastest link that sent anything, the earlier one (the ranking's order) on a tie. */
internal fun bestLink(readings: List<LinkReading>): LinkReading? =
    readings.filter { it.firstByteMs != null }.maxByOrNull { it.bitsPerSecond }

/** The order a race shows its links in: those that pass first, each part by rate. */
internal fun raceOrder(readings: List<LinkReading>): List<LinkReading> =
    readings.sortedWith(compareByDescending<LinkReading> { it.passes }.thenByDescending { it.bitsPerSecond })

/**
 * The link a race picks: the fastest passing one of the highest resolution any link passed at, since a proven lower
 * resolution beats an unproven higher one; a doubtful one only in a race of doubtful links. When it plays smoothly
 * and a link that holds later episodes of [episode] plays smoothly too, that one, so the next episode needs no
 * search.
 */
internal fun pickPassing(readings: List<LinkReading>, episode: EpisodeKey?): LinkReading? {
    val passing = trustedFirst(readings).filter { it.passes }
    val resolution = passing.maxOfOrNull { it.target.resolution.value } ?: return null
    val atBest = passing.filter { it.target.resolution.value == resolution }
    val best = bestLink(atBest) ?: return null
    if (episode == null || best.verdict != LinkVerdict.SMOOTH) return best
    val packs = atBest.filter { reading ->
        reading.verdict == LinkVerdict.SMOOTH && reading.episodeFiles.keys.any { it > episode }
    }
    return bestLink(packs) ?: best
}

/** How far a link that keeps buffering is from playing without a stall. */
internal data class BufferProgress(
    val target: LinkProbeTarget,
    val heldBytes: Long,
    val neededBytes: Long,
    val bitsPerSecond: Double,
) {
    // Seconds until [neededBytes] are in at this rate; none while nothing comes.
    val etaSeconds: Int?
        get() = if (bitsPerSecond <= 0) null else ceil((neededBytes - heldBytes).coerceAtLeast(0) * 8 / bitsPerSecond).toInt()
}

/** What a finder ends with. */
internal sealed interface FinderOutcome {
    // [reading] passed a race, or, [buffered], held enough for no stall, or was played early by the user.
    data class Found(val reading: LinkReading, val buffered: Boolean) : FinderOutcome

    // Proven a short while ago: plays without a race.
    data class Remembered(val target: LinkProbeTarget) : FinderOutcome

    data object Offline : FinderOutcome

    data object NothingSent : FinderOutcome

    // Even buffering would take longer than [MaxBufferSeconds].
    data object TooSlow : FinderOutcome
}

/**
 * Finds the link to play: one of the highest resolution remembered as proven (when [trustMemory]), else races the
 * best ranked links of the highest resolution (filled up from the next one's when it has fewer than [RaceSize]),
 * and the next resolution's when none passes, at most [MaxRaces] times. The winner reads on for [prebufferSeconds]
 * of video, parked for later, when asked.
 *
 * With no link passing, the fastest one that sent anything buffers alone, reported to [onBuffering] every second,
 * until it holds what it needs for no stall at its own rate (or [prebufferSeconds], whichever is more) or [playNow]
 * says so; when that would take longer than [MaxBufferSeconds], or it sends nothing for [SilentBufferSeconds],
 * nothing plays.
 */
internal suspend fun findBestLink(
    rungs: List<List<LinkProbeTarget>>,
    memory: LinkMemory,
    episode: EpisodeKey?,
    // The running race's readings, every second.
    onReadings: (List<LinkReading>) -> Unit,
    onBuffering: (BufferProgress) -> Unit = {},
    playNow: () -> Boolean = { false },
    trustMemory: Boolean = true,
    prebufferSeconds: Int = 0,
    probe: suspend (
        targets: List<LinkProbeTarget>,
        windowMs: Long,
        aheadSeconds: Int,
        onReadings: (List<LinkReading>) -> Unit,
        keep: (List<LinkReading>) -> Keep?,
    ) -> List<LinkReading> = LinkProbe::probe,
): FinderOutcome {
    fun remembered(targets: List<LinkProbeTarget>): FinderOutcome? =
        targets.firstOrNull { trustMemory && memory.isProven(it.infoHash) }?.let(FinderOutcome::Remembered)

    remembered(rungs.firstOrNull().orEmpty())?.let { return it }
    val all = mutableListOf<LinkReading>()
    val racePositions = HashMap<String, Int>()
    repeat(MaxRaces) {
        val race = nextRace(rungs, racePositions.keys)
        if (race.isEmpty()) return@repeat
        race.forEachIndexed { position, target -> racePositions[target.infoHash] = position }
        var found: LinkReading? = null
        val readings = probe(race, ProbeWindowMs, prebufferSeconds, onReadings) { readings ->
            pickPassing(readings, episode)?.let { picked ->
                found = picked
                Keep(picked, park = prebufferSeconds > 0) { held, _ -> held < picked.target.videoBytes(prebufferSeconds) }
            }
        }
        all += readings
        memory.remember(readings)
        found?.let { return FinderOutcome.Found(it, buffered = false) }
        if (readings.all { it.verdict == LinkVerdict.OFFLINE }) return FinderOutcome.Offline
        remembered(rungs.drop(1).flatten())?.let { return it }
    }
    val fallback = bestLink(trustedFirst(all)) ?: return FinderOutcome.NothingSent
    val target = fallback.target
    // Alone, it reads faster by about the share of the line it got in its race.
    val aloneEstimate = fallback.bitsPerSecond / raceShare(racePositions.getValue(target.infoHash))
    val estimate = BufferProgress(target, fallback.heldBytes, target.noStallBytes(aloneEstimate), aloneEstimate)
    if ((estimate.etaSeconds ?: Int.MAX_VALUE) > MaxBufferSeconds) return FinderOutcome.TooSlow
    var kept: LinkReading? = null
    var tooSlow = false
    var seconds = 0
    var sendingSince: Int? = null
    probe(listOf(target), 0, prebufferSeconds, {}) { readings ->
        Keep(readings.first().also { kept = it }, park = prebufferSeconds > 0) { held, rate ->
            seconds++
            if (held > 0 && sendingSince == null) sendingSince = seconds
            val needed = maxOf(target.noStallBytes(rate), target.videoBytes(prebufferSeconds))
            val progress = BufferProgress(target, held, needed, rate)
            onBuffering(progress)
            // Its engine joins the swarm afresh, which took over 10 s on a busy evening; its rate settles over its
            // first window of sending.
            tooSlow = sendingSince?.let { since ->
                (seconds - since) * 1000L >= ProbeWindowMs && (progress.etaSeconds ?: Int.MAX_VALUE) > MaxBufferSeconds
            } ?: (seconds >= SilentBufferSeconds)
            held < needed && !tooSlow && !playNow()
        }
    }
    val buffered = kept ?: return FinderOutcome.NothingSent
    return if (tooSlow) FinderOutcome.TooSlow else FinderOutcome.Found(buffered, buffered = true)
}

/** The readings of links whose name fits, unless all are doubtful. */
private fun trustedFirst(readings: List<LinkReading>): List<LinkReading> =
    readings.filterNot { it.target.doubtful }.ifEmpty { readings }

/**
 * The next race: the best [RaceSize] links of the highest resolution not raced yet, filled up from the next
 * resolution's when it has fewer, so a resolution with one link still leaves a fallback measured alongside.
 */
internal fun nextRace(rungs: List<List<LinkProbeTarget>>, probed: Set<String>): List<LinkProbeTarget> {
    val open = rungs.map { rung -> rung.filter { it.infoHash !in probed } }.filter { it.isNotEmpty() }
    val top = open.firstOrNull()?.take(RaceSize) ?: return emptyList()
    return top + open.getOrNull(1).orEmpty().take(RaceSize - top.size)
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

/**
 * How many bytes a probe needs at most in its window: reading faster than [MarginCap] times the bitrate tells nothing
 * more.
 */
internal fun LinkProbeTarget.probeBudgetBytes(windowMs: Long): Long =
    (neededBitsPerSecond / 8 * MarginCap * windowMs / 1000).toLong()

/** The bytes of [seconds] of this stream's video. */
internal fun LinkProbeTarget.videoBytes(seconds: Int): Long = (neededBitsPerSecond / 8 * seconds).toLong()

/**
 * The share of its own rate a link gets at [position] in its race: the median over the race window, against a fresh
 * reading of the same link alone (20 races of two behind the VPN, 2026-11-17). The first link keeps its rate; the
 * second's spreads widely (p25–p75 0.01–0.83), so this only screens out links hopeless even alone.
 */
internal fun raceShare(position: Int): Double = if (position == 0) 1.0 else 0.28

/**
 * How long every race runs. It decides from the whole window, not from a fast first second: on the overnight probes,
 * 10 s picked a link that played for every title, while the first link proven picked faster but less surely.
 */
internal const val ProbeWindowMs = 10_000L

// The share of its own rate that a buffering link is counted on: see [noStallBytes].
private const val BufferRateMargin = 0.8

// Longer than this, the user would rather pick a link or wait for another time.
internal const val MaxBufferSeconds = 10 * 60

// A buffering link that sent nothing for this long is given up.
internal const val SilentBufferSeconds = 30

// More links started together starve each other behind the VPN: a link passed in 75 % of races of two, 58 % of three
// and 65 % of four, and none picked better than two (20 rungs, 2026-11-17).
private const val RaceSize = 2
private const val MaxRaces = 2
// At this share of the bitrate or more, a passing link plays smoothly.
private const val SmoothShare = 1.5
internal const val MarginCap = 3.0
private const val PassBufferSeconds = 5

private fun bitsPerSecond(from: LinkProbeSample, to: LinkProbeSample): Double {
    val seconds = (to.elapsedMs - from.elapsedMs) / 1000.0
    return if (seconds <= 0) 0.0 else (to.receivedBytes - from.receivedBytes) * 8 / seconds
}
