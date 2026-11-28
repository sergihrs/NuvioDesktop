package com.nuvio.app.features.streams

import com.nuvio.app.features.debrid.DebridStreamResolution
import kotlin.math.ceil

/**
 * Tries a torrent stream the way playback reads it, on an engine of its own that never uploads, to tell whether its
 * swarm keeps up with its bitrate. The link [probe]'s `keep` takes reads on as its [Keep] says and leaves its pieces
 * for the playback that follows (kept aside until [adoptPrepared] hands them over, when parked); a link not kept has
 * its pieces deleted.
 */
internal expect object LinkProbe {
    val isAvailable: Boolean

    /**
     * Reads [target] until it passes, or for as long as a try lasts ([triesOn]) when [trying], else not at all; then
     * [keep] says whether it reads on.
     */
    suspend fun probe(target: LinkProbeTarget, trying: Boolean, keep: (LinkReading) -> Keep?): LinkReading

    /** Hands the pieces a probe parked for this torrent to the playback that starts it next. */
    suspend fun adoptPrepared(infoHash: String): Boolean

    /** The episodes the playing torrent holds a file for. */
    suspend fun episodeFiles(infoHash: String): Map<EpisodeKey, EpisodeFile>

    /**
     * Reads the playing stream at [url] from [fromByte] on, without playing it, while [keepReading] says so, asked
     * every second with the bytes read and the rate since the first one.
     */
    suspend fun readAhead(url: String, fromByte: Long, keepReading: (heldBytes: Long, bitsPerSecond: Double) -> Boolean)

    fun loadMemory(): String?

    fun saveMemory(payload: String)
}

/**
 * The link a probe keeps after its try. It reads on while [readOn] says so, asked every second with the bytes it
 * holds and its rate since its first byte; then its pieces go to the stream cache, or wait for
 * [LinkProbe.adoptPrepared] when [park]ed.
 */
internal class Keep(
    val park: Boolean,
    val readOn: (heldBytes: Long, bitsPerSecond: Double) -> Boolean,
)

/** A link to try, with the bitrate it needs: its size over the runtime. */
class LinkProbeTarget(
    val stream: StreamItem,
    val infoHash: String,
    val resolution: DebridStreamResolution,
    val sizeBytes: Long,
    val neededBitsPerSecond: Double,
) {
    /** The video's length, from its size and bitrate; none when the bitrate is unknown. */
    val runtimeSeconds: Double
        get() = if (neededBitsPerSecond > 0) sizeBytes * 8 / neededBitsPerSecond else 0.0
}

/**
 * One reading of a try, every second: the bytes read so far, and how many tracker and DHT answers the engine has had,
 * which tells a dead swarm from no network at all.
 */
internal data class LinkProbeSample(
    val elapsedMs: Long,
    val receivedBytes: Long,
    val networkReplies: Int,
)

internal enum class LinkVerdict { WAITING, OFFLINE, NO_PEERS, TOO_SLOW, PASSES }

internal data class LinkReading(
    val target: LinkProbeTarget,
    val firstByteMs: Long?,
    // Bits per second read from the first byte on.
    val bitsPerSecond: Double,
    // Bits per second over the last [RecentWindowMs], once it has sent that long; else [bitsPerSecond].
    val recentBitsPerSecond: Double,
    // Its recent rate is above the one of the window before: still ramping up.
    val rising: Boolean,
    val heldBytes: Long,
    val pieceBytes: Long?,
    // The episodes the torrent holds a file for, once its file list is known.
    val episodeFiles: Map<EpisodeKey, EpisodeFile>,
    val verdict: LinkVerdict,
) {
    val passes: Boolean get() = verdict == LinkVerdict.PASSES
}

/**
 * Rates a try. A link passes once it holds [PassBufferSeconds] of video and reads at [PassRateShare] times its bitrate,
 * since its first byte or over its last [RecentWindowMs]: a swarm takes 5-10 s to ramp up, which the rate since the
 * first byte carries along. Replayed on 326 links read for 45 s on 72 titles (2026-11-18), the recent rate raised the
 * share of the links that played found in 15 s from 86 to 92 %, and 94 % of the passes played on without a stall
 * (95 % before).
 */
internal fun readLinkProbe(
    target: LinkProbeTarget,
    samples: List<LinkProbeSample>,
    pieceBytes: Long?,
    episodeFiles: Map<EpisodeKey, EpisodeFile>,
    finished: Boolean,
): LinkReading {
    val start = samples.indexOfFirst { it.receivedBytes > 0 }
    val held = samples.lastOrNull()?.receivedBytes ?: 0L
    val rate = rateSinceFirstByte(samples)
    val lastMs = samples.lastOrNull()?.elapsedMs ?: 0L
    val sendingMs = samples.getOrNull(start)?.let { lastMs - it.elapsedMs } ?: 0L
    // The bytes held at [ms]: the last reading by then (readings may skip seconds without new bytes).
    fun heldAt(ms: Long) = samples.lastOrNull { it.elapsedMs <= ms }?.receivedBytes ?: 0L
    fun rateOver(endMs: Long) = (heldAt(endMs) - heldAt(endMs - RecentWindowMs)) * 8000.0 / RecentWindowMs
    val recent = if (sendingMs >= RecentWindowMs) rateOver(lastMs) else rate
    return LinkReading(
        target = target,
        firstByteMs = samples.getOrNull(start)?.elapsedMs,
        bitsPerSecond = rate,
        recentBitsPerSecond = recent,
        rising = sendingMs >= RecentWindowMs && recent > rateOver(lastMs - RecentWindowMs),
        heldBytes = held,
        pieceBytes = pieceBytes,
        episodeFiles = episodeFiles,
        verdict = when {
            start >= 0 && held >= target.videoBytes(PassBufferSeconds) &&
                maxOf(rate, recent) >= PassRateShare * target.neededBitsPerSecond -> LinkVerdict.PASSES
            start >= 0 -> LinkVerdict.TOO_SLOW
            !finished -> LinkVerdict.WAITING
            samples.none { it.networkReplies > 0 } -> LinkVerdict.OFFLINE
            else -> LinkVerdict.NO_PEERS
        },
    )
}

/**
 * Bits per second from the reading before the first byte (when nothing had come yet) to the last one: steadier than
 * the last seconds, which jump with each piece. None before the first byte.
 */
internal fun rateSinceFirstByte(samples: List<LinkProbeSample>): Double {
    val start = samples.indexOfFirst { it.receivedBytes > 0 }
    if (start < 0) return 0.0
    val origin = if (start == 0) LinkProbeSample(0, 0, 0) else samples[start - 1]
    val last = samples.last()
    val seconds = (last.elapsedMs - origin.elapsedMs) / 1000.0
    return if (seconds <= 0) 0.0 else (last.receivedBytes - origin.receivedBytes) * 8 / seconds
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

/**
 * Whether a try [elapsedMs] in goes on: for [TryWindowMs], and up to [MaxTryMs] while its rate still rises. Replayed,
 * that found 98 % of the links that played (92 % in 15 s) for 1.8 s more per failed try.
 */
internal fun LinkReading.triesOn(elapsedMs: Long): Boolean =
    elapsedMs < TryWindowMs || (rising && elapsedMs < MaxTryMs)

/**
 * Whether a try [elapsedMs] in has had no peer and no byte for long enough to be given up early: of 397 links that
 * sent anything in the 2026-11-18 reads, 2 had their first peer after 10 s.
 */
internal fun noPeerYet(heldBytes: Long, peers: Int, elapsedMs: Long): Boolean =
    heldBytes == 0L && peers == 0 && elapsedMs >= NoPeerGiveUpMs

/**
 * Of the links tried that sent anything, the one that would hold what it needs for no stall soonest at its recent rate
 * (a 720p link at a third of the rate can be ready long before a 4K one); the earlier one on a tie.
 */
internal fun quickestToBuffer(readings: List<LinkReading>): LinkReading? =
    readings.filter { it.firstByteMs != null }.minByOrNull { it.bufferSeconds() }

/** Whether buffering [reading]'s link could take longer than [MaxBufferSeconds] from the start. */
internal fun tooSlowToBuffer(reading: LinkReading): Boolean = reading.bufferSeconds() > MaxBufferSeconds

private fun LinkReading.bufferSeconds(): Int =
    BufferProgress(target, 0, target.noStallBytes(recentBitsPerSecond), recentBitsPerSecond).etaSeconds
        ?: Int.MAX_VALUE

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

    val share: Double
        get() = if (neededBytes > 0) (heldBytes.toDouble() / neededBytes).coerceIn(0.0, 1.0) else 1.0
}

/**
 * A link buffering until it holds what it needs for no stall at its own rate (or [prebufferSeconds] of video, whichever
 * is more), reported to [onBuffering] every second, or until [playNow] says so. It becomes [tooSlow] when that would
 * take longer than [MaxBufferSeconds] after its first window of sending, or when it sends nothing for
 * [SilentBufferSeconds]: a link reading afresh joins its swarm again, which took over 10 s on a busy evening.
 */
internal class NoStallBuffer(
    private val target: LinkProbeTarget,
    private val prebufferSeconds: Int,
    private val onBuffering: (BufferProgress) -> Unit,
    private val playNow: () -> Boolean,
) {
    var tooSlow = false
        private set
    private var seconds = 0
    private var sendingSince: Int? = null

    /** Asked every second; whether to read on. */
    fun readOn(heldBytes: Long, bitsPerSecond: Double): Boolean {
        seconds++
        if (heldBytes > 0 && sendingSince == null) sendingSince = seconds
        val needed = maxOf(target.noStallBytes(bitsPerSecond), target.videoBytes(prebufferSeconds))
        val progress = BufferProgress(target, heldBytes, needed, bitsPerSecond)
        onBuffering(progress)
        tooSlow = sendingSince?.let { since ->
            (seconds - since) * 1000L >= BufferJudgedAfterMs &&
                (progress.etaSeconds ?: Int.MAX_VALUE) > MaxBufferSeconds
        } ?: (seconds >= SilentBufferSeconds)
        return heldBytes < needed && !tooSlow && !playNow()
    }
}

/** What a finder ends with. */
internal sealed interface FinderOutcome {
    // [reading] passed its try, or held enough for no stall, or was played early by the user.
    data class Found(val reading: LinkReading) : FinderOutcome

    data object Offline : FinderOutcome

    data object NothingSent : FinderOutcome

    // Even buffering would take longer than [MaxBufferSeconds].
    data object TooSlow : FinderOutcome
}

/**
 * Finds the link to play from a [bestLinkQueue], trying one link at a time (see [triesOn]): the first to pass is kept
 * and reads on for [prebufferSeconds] of video, parked for later, when asked. With none passing, the one tried that
 * would be ready soonest buffers alone (see [NoStallBuffer]); nothing plays when that is too slow.
 */
internal suspend fun findBestLink(
    queue: List<LinkProbeTarget>,
    memory: LinkMemory,
    onBuffering: (BufferProgress) -> Unit = {},
    playNow: () -> Boolean = { false },
    prebufferSeconds: Int = 0,
    probe: suspend (target: LinkProbeTarget, trying: Boolean, keep: (LinkReading) -> Keep?) -> LinkReading =
        LinkProbe::probe,
): FinderOutcome {
    val tried = mutableListOf<LinkReading>()
    for (target in queue) {
        val reading = probe(target, true) { reading ->
            if (reading.passes) {
                Keep(park = prebufferSeconds > 0) { held, _ -> held < target.videoBytes(prebufferSeconds) }
            } else {
                null
            }
        }
        memory.remember(reading)
        if (reading.passes) return FinderOutcome.Found(reading)
        if (reading.verdict == LinkVerdict.OFFLINE) return FinderOutcome.Offline
        tried += reading
    }
    val fallback = quickestToBuffer(tried) ?: return FinderOutcome.NothingSent
    if (tooSlowToBuffer(fallback)) return FinderOutcome.TooSlow
    val buffer = NoStallBuffer(fallback.target, prebufferSeconds, onBuffering, playNow)
    val buffered = probe(fallback.target, false) { Keep(park = prebufferSeconds > 0, buffer::readOn) }
    return if (buffer.tooSlow) FinderOutcome.TooSlow else FinderOutcome.Found(buffered)
}

/**
 * The links to try, in order: up to two 2160p links by listed seeders, then up to two 1080p (the ranking's pick and
 * the most seeded one), then one 720p; the other resolutions only when none of those is left. With fewer than
 * [MinLinks] torrents in that, the next 1080p, 720p and other links make up the rest (see [withBackups]). Each torrent
 * is tried once. [first] (a remembered pack or link) leads when it is listed and would be tried at all; torrents found
 * dead a short while ago are left out.
 *
 * Links whose name points at something else (see [ReleaseTitleCheck]) are never played without the user picking them:
 * in "Arcane" S02E05 (2026-11-27) one named "Arcane S02" holds One Piece's S02E05, and as the second 4K link it played
 * before every 1080p one. Only a movie or first-season episode named with another year comes after all the others, in
 * the same order: the right film is likelier at a lower resolution than under another year, a remake's ("Pulse" 2001
 * against Cinemeta's 2005 is the film; "Dune" 1984 in "Dune" 2021 is not, nor "ONE PIECE 2023 S01E01" in the 1999
 * anime).
 *
 * A 2160p link is tried only when its list entry shows real 4K (see [RankedStream.fakeUhd]) and it lists at least
 * [UhdSeedersPerMbps] seeders per Mbit/s of its bitrate. Replayed on the 72 titles, that picked real 4K for 18, a
 * starved or fake one for none (the order of the ranking alone: 25), with 1.15 tries per title and 18 s to play at the
 * p90.
 */
internal fun bestLinkQueue(
    streams: List<StreamItem>,
    runtimeMinutes: Int?,
    expected: ExpectedRelease?,
    memory: LinkMemory,
    first: String? = null,
): List<LinkProbeTarget> {
    val tried = rankStreams(streams, runtimeMinutes, expected, memory::pieceBytes).mapValues { (resolution, streams) ->
        streams.filter { stream ->
            stream.stream.p2pInfoHash?.let(memory::isDead) == false &&
                (resolution != DebridStreamResolution.P2160 ||
                    !stream.fakeUhd && stream.seeders >= stream.bitsPerSecond / 1_000_000 * UhdSeedersPerMbps)
        }
    }
    fun with(doubt: Doubt?) = tried.mapValues { (_, streams) -> streams.filter { it.doubt == doubt } }
    val trusted = with(doubt = null)
    val lead = first?.let { hash -> trusted.values.flatten().firstOrNull { it.stream.p2pInfoHash == hash } }
    val others = byTiers(trusted.mapValues { (_, streams) -> streams.filter { it !== lead } })
    val fitting = withBackups(listOfNotNull(lead) + others, trusted)
    val anotherYear = with(Doubt.YEAR)
    val year = withBackups(byTiers(anotherYear), anotherYear)
    return (fitting + year).distinctBy { it.stream.p2pInfoHash }.map { candidate ->
        LinkProbeTarget(
            stream = candidate.stream,
            infoHash = candidate.stream.p2pInfoHash.orEmpty(),
            resolution = candidate.resolution,
            sizeBytes = candidate.size,
            neededBitsPerSecond = candidate.bitsPerSecond,
        )
    }
}

/**
 * [picks], one link per torrent, and when that is under [MinLinks], the next links of [byResolution]'s 1080p, 720p and
 * then other rankings (never more 2160p ones) up to it. "One Piece" S01E01 (2026-11-28) listed 156 fitting 1080p
 * links, and the ranking's pick was also the most seeded: one link was tried, a 1071-episode batch whose 160 listed
 * seeders sent 144 kbit/s of the 2560 it needed, and after 15 s playback ended on "Sources too slow to play".
 */
private fun withBackups(
    picks: List<RankedStream>,
    byResolution: Map<DebridStreamResolution, List<RankedStream>>,
): List<RankedStream> {
    val distinctPicks = picks.distinctBy { it.stream.p2pInfoHash }
    val backups = byResolution.keys
        .filter { it != DebridStreamResolution.P2160 }
        .sortedWith(compareBy<DebridStreamResolution> { it !in Tiers }.thenByDescending { it.value })
        .flatMap { byResolution.getValue(it) }
    return (distinctPicks + backups).distinctBy { it.stream.p2pInfoHash }.take(maxOf(distinctPicks.size, MinLinks))
}

// Links tried before giving up, when the list has them: at 15 s a try, 75 s before the best one tried buffers.
private const val MinLinks = 5

/** The links of [byResolution] [bestLinkQueue] tries, in its order. */
private fun byTiers(byResolution: Map<DebridStreamResolution, List<RankedStream>>): List<RankedStream> = buildList {
    fun of(resolution: DebridStreamResolution) = byResolution[resolution].orEmpty()
    addAll(of(DebridStreamResolution.P2160).sortedByDescending { it.seeders }.take(2))
    val hd = of(DebridStreamResolution.P1080)
    addAll(listOfNotNull(hd.firstOrNull(), hd.maxByOrNull { it.seeders }))
    addAll(of(DebridStreamResolution.P720).take(1))
    if (isEmpty()) {
        byResolution.keys.filter { it !in Tiers }.sortedByDescending { it.value }.forEach { resolution ->
            of(resolution).firstOrNull()?.let(::add)
        }
    }
}

private val Tiers = setOf(DebridStreamResolution.P2160, DebridStreamResolution.P1080, DebridStreamResolution.P720)

/** The bytes of [seconds] of this stream's video. */
internal fun LinkProbeTarget.videoBytes(seconds: Int): Long = (neededBitsPerSecond / 8 * seconds).toLong()

/**
 * How long a link is tried before the next one, unless its rate still rises. Passing links passed at a median of 5 s
 * (p90 14 s); waiting 20 s for every link found 6 % more of them but cost 5 s more on every failure.
 */
internal const val TryWindowMs = 15_000L

// The longest a try runs while its rate still rises.
internal const val MaxTryMs = 30_000L

private const val RecentWindowMs = 5_000L

private const val NoPeerGiveUpMs = 10_000L

// 4K links with fewer listed seeders per Mbit/s played in 7 of 70 reads, those with more in 66 of 94.
private const val UhdSeedersPerMbps = 1.0

// The share of its own rate that a buffering link is counted on: see [noStallBytes].
private const val BufferRateMargin = 0.8

// Longer than this, the user would rather pick a link or wait for another time.
internal const val MaxBufferSeconds = 10 * 60

// A buffering link that sent nothing for this long is given up.
internal const val SilentBufferSeconds = 30

// How long a buffering link sends before its rate is trusted to tell the time it needs.
private const val BufferJudgedAfterMs = 10_000L

private const val PassBufferSeconds = 5
private const val PassRateShare = 1.25
