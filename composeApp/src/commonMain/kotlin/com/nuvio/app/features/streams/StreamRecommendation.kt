package com.nuvio.app.features.streams

import androidx.compose.runtime.compositionLocalOf
import com.nuvio.app.features.debrid.DebridStreamEncode
import com.nuvio.app.features.debrid.DebridStreamFacts
import com.nuvio.app.features.debrid.DebridStreamMetadata
import com.nuvio.app.features.debrid.DebridStreamPreferences
import com.nuvio.app.features.debrid.DebridStreamResolution
import com.nuvio.app.features.debrid.DebridStreamVisualTag
import kotlin.math.ceil
import kotlin.math.floor

/** The runtime in minutes of what the stream list is for, which tells how well each stream is compressed. */
internal val LocalStreamRuntimeMinutes = compositionLocalOf<Int?> { null }

/** What the stream list is for, which tells a stream named for something else. */
internal val LocalExpectedRelease = compositionLocalOf<ExpectedRelease?> { null }

/** A stream list with each resolution's recommended stream moved to the top of that resolution's streams. */
internal data class StreamRecommendation(
    val streams: List<StreamItem>,
    val recommended: Set<StreamItem>,
)

/**
 * Recommends, per resolution, one stream of a list whose streams state their seeders, as torrent lists do. Torrents
 * with far fewer seeders than the list's usual ones are left out, and so are encodes too starved for their resolution;
 * of the rest, the smallest one about as well seeded as the best, a remux-sized one only when nothing else is left.
 * The audio and subtitles are left to the swarm: names rarely tell them, and a well-seeded release usually has the
 * expected ones. Streams whose names point at something else than [expected] come after all others, and torrents
 * whose [pieceBytes] are known to be big after the others as well seeded. Only streams [among] accepts can be
 * recommended. Nothing is recommended without [runtimeMinutes], nor for a resolution where no stream qualifies.
 */
internal fun recommendStreams(
    streams: List<StreamItem>,
    runtimeMinutes: Int?,
    expected: ExpectedRelease? = null,
    pieceBytes: (infoHash: String) -> Long? = { null },
    among: (StreamItem) -> Boolean = { true },
): StreamRecommendation {
    val ranking = ranking(streams, runtimeMinutes, expected, pieceBytes, among)
    val picks = ranking?.byResolution?.mapValues { (_, ranked) -> ranked.first().stream }
    if (picks.isNullOrEmpty()) return StreamRecommendation(streams, emptySet())

    val placed = HashSet<DebridStreamResolution>()
    val ordered = buildList {
        streams.forEach { stream ->
            val resolution = ranking.facts.getValue(stream).resolution
            val pick = picks[resolution]
            if (pick != null && placed.add(resolution)) add(pick)
            if (stream !== pick) add(stream)
        }
    }
    return StreamRecommendation(ordered, picks.values.toSet())
}

/**
 * The streams [recommendStreams] chooses from, per resolution, best first: its pick, the other smallest streams about
 * as well seeded as the best, then the rest by seeders, remux-sized ones last. Empty where it recommends nothing.
 */
internal fun rankStreams(
    streams: List<StreamItem>,
    runtimeMinutes: Int?,
    expected: ExpectedRelease? = null,
    pieceBytes: (infoHash: String) -> Long? = { null },
): Map<DebridStreamResolution, List<RankedStream>> =
    ranking(streams, runtimeMinutes, expected, pieceBytes) { true }?.byResolution.orEmpty()

private class Ranking(
    val facts: Map<StreamItem, DebridStreamFacts>,
    val byResolution: Map<DebridStreamResolution, List<RankedStream>>,
)

private fun ranking(
    streams: List<StreamItem>,
    runtimeMinutes: Int?,
    expected: ExpectedRelease?,
    pieceBytes: (infoHash: String) -> Long?,
    among: (StreamItem) -> Boolean,
): Ranking? {
    if (runtimeMinutes == null || runtimeMinutes <= 0) return null
    val seeders = streams.mapNotNull { it.statedSeeders() }.sorted()
    if (seeders.isEmpty()) return null
    val minSeeders = minSeeders(seeders)
    val facts = streams.associateWith { DebridStreamMetadata.facts(it, DebridStreamPreferences()) }
    val titleCheck = expected?.let { ReleaseTitleCheck(it, streams) }
    val byResolution = streams
        .filter(among)
        .mapNotNull { stream ->
            RankedStream.of(
                stream = stream,
                facts = facts.getValue(stream),
                runtimeMinutes = runtimeMinutes,
                doubt = titleCheck?.doubt(stream),
                bigPieces = stream.p2pInfoHash?.let(pieceBytes)?.let { it >= BigPieceBytes } == true,
                bigPack = expected?.season != null && stream.isBigPack(),
            )
        }
        .filter { it.seeders >= minSeeders }
        .groupBy { it.resolution }
        .mapValues { (_, candidates) -> rank(candidates) }
    return Ranking(facts, byResolution)
}

/**
 * Seeders a torrent needs to count: an eighth of the list's upper quartile (three halvings below the well-seeded
 * ones), but never under [FewSeeders] and never over [EnoughSeeders]. When no torrent has that many, the half
 * as well seeded as the best one still count.
 */
private fun minSeeders(sortedSeeders: List<Int>): Double {
    val threshold = (upperQuartile(sortedSeeders) / 8).coerceIn(FewSeeders, EnoughSeeders)
    val best = sortedSeeders.last()
    return if (best >= threshold) threshold else maxOf(1.0, best / 2.0)
}

private fun upperQuartile(sorted: List<Int>): Double {
    val position = (sorted.size - 1) * 0.75
    val low = sorted[floor(position).toInt()]
    val high = sorted[ceil(position).toInt()]
    return low + (high - low) * (position - floor(position))
}

/**
 * Smallest first among the streams with at least half the best one's seeders, those with big pieces last among them,
 * then the rest by seeders; bloated ones only after all others, big packs of a show after those, and doubtful ones
 * last.
 */
private fun rank(candidates: List<RankedStream>): List<RankedStream> {
    val (doubtful, trusted) = candidates.partition { it.doubtful }
    return rankTrusted(trusted) + rankTrusted(doubtful)
}

/**
 * A show's big packs (see [isBigPack]) come after its other streams, whatever their seeders: their pieces are big and
 * their swarms start late. Of 13 such packs and 13 other streams of the same 9 episode lists, each read two or three
 * times from the file start (2026-11-28), the packs passed a try within 15 s in 9 of 27 reads (median 7 s), the
 * others in 17 of 27 (3 s); 9 of the packs had pieces of 8 MiB or more, 2 of the others. "One Piece" S01E01 ranked a
 * 1071-episode batch first (160 seeders): 1 of 3 reads passed, the season-1 pack now first (45) passed all 3 at 3 s.
 * Movie collections passed as often as the single films after them (6 and 5 of 6 reads), so they keep their place.
 */
private fun rankTrusted(candidates: List<RankedStream>): List<RankedStream> {
    val (packs, others) = candidates.partition { it.bigPack }
    return rankUnpacked(others) + rankUnpacked(packs)
}

private fun rankUnpacked(candidates: List<RankedStream>): List<RankedStream> {
    val (bloated, preferred) = candidates.partition { it.bloated }
    return rankBySize(preferred) + rankBySize(bloated)
}

private fun rankBySize(candidates: List<RankedStream>): List<RankedStream> {
    if (candidates.isEmpty()) return candidates
    val mostSeeders = candidates.maxOf { it.seeders }
    val (wellSeeded, thinner) = candidates.partition { it.seeders * 2 >= mostSeeders }
    return wellSeeded.sortedWith(
        compareBy<RankedStream> { it.bigPieces }.thenBy { it.size }.thenByDescending { it.seeders },
    ) + thinner.sortedByDescending { it.seeders }
}

// Pieces this big hold the playable start back until each one is whole: of the probed links of 53 titles, those with
// pieces of 8 MiB or more played well 54 % of the time, those with 2 to 8 MiB 78 %. Addons don't state the piece
// size, so only a torrent probed or played before is known to have them.
internal const val BigPieceBytes = 8L shl 20

/**
 * A stream that can be recommended: it states its seeders and size, and is a sound encode of a known resolution.
 * Playing it takes [bitsPerSecond], its size over the runtime. A 2160p one whose list entry shows it is no real 4K
 * is [fakeUhd]: an AI-made picture, a 1080p cut from a UHD source ("1080p" in its name too), or video under
 * [RealUhdHevcMbps]. Of 241 2160p links read on 72 titles (2026-11-18), those three signals kept 164, every one of
 * them 3840 wide at 10 Mbit/s or more, and dropped all the 1920-wide and starved ones.
 */
internal class RankedStream private constructor(
    val stream: StreamItem,
    val resolution: DebridStreamResolution,
    val seeders: Int,
    val size: Long,
    val bitsPerSecond: Double,
    val bloated: Boolean,
    val doubt: Doubt?,
    val bigPieces: Boolean,
    val bigPack: Boolean,
    val fakeUhd: Boolean,
) {
    val doubtful: Boolean get() = doubt != null

    companion object {
        fun of(
            stream: StreamItem,
            facts: DebridStreamFacts,
            runtimeMinutes: Int,
            doubt: Doubt?,
            bigPieces: Boolean,
            bigPack: Boolean,
        ): RankedStream? {
            val seeders = stream.statedSeeders() ?: return null
            val size = facts.size ?: stream.statedSize() ?: return null
            val (starved, remux) = bitrateLimits[facts.resolution] ?: return null
            val names = stream.names()
            if (names.any { junkRegex.containsMatchIn(it) }) return null
            val bitsPerSecond = size * 8.0 / (runtimeMinutes * 60)
            val h264Equivalent = bitsPerSecond / 1_000_000 * (codecGain[facts.encode] ?: 1.0)
            if (h264Equivalent < starved) return null
            return RankedStream(
                stream,
                facts.resolution,
                seeders,
                size,
                bitsPerSecond,
                bloated = h264Equivalent > remux,
                doubt = doubt,
                bigPieces = bigPieces,
                bigPack = bigPack,
                fakeUhd = facts.resolution == DebridStreamResolution.P2160 && (
                    DebridStreamVisualTag.AI in facts.visualTags ||
                        names.any { it.contains("1080p", ignoreCase = true) } ||
                        uhdVideoHevcMbps(bitsPerSecond, facts.encode) < RealUhdHevcMbps
                    ),
            )
        }

        /**
         * The video's HEVC-equivalent Mbit/s from the file's rate, about a tenth of which is audio. A 2160p stream
         * that names no codec counts as HEVC, as nearly all of them are.
         */
        private fun uhdVideoHevcMbps(bitsPerSecond: Double, encode: DebridStreamEncode): Double {
            val hevcGain = codecGain.getValue(DebridStreamEncode.HEVC)
            val gain = codecGain[encode] ?: if (encode == DebridStreamEncode.UNKNOWN) hevcGain else 1.0
            return bitsPerSecond * VideoShare / 1_000_000 * gain / hevcGain
        }

        // Real 4K, untouched or encoded at crf 17 or better, ran from 12 Mbit/s up; the 6 Mbit/s re-encodes and the
        // blocky 3.2 Mbit/s one checked by eye (Arcane S1E7) sat well under this.
        private const val RealUhdHevcMbps = 10.0
        private const val VideoShare = 0.9

        // H.264-equivalent Mbit/s: below the first the picture breaks up, above the second it is about a remux. The
        // 1080p floor sits a fifth under a 10-bit x265 re-encode (2.1 by its size and runtime) that scored VMAF 93,
        // lowest frame 87, against its WEB-DL source (2026-11-04); the remux limits for 2160p and 1080p are from 1325
        // real streams (2026-10-31); the other resolutions are scaled from those. A stream of no stated resolution can't
        // be judged either way: it ranks below all others, as the last resort of titles with nothing better.
        private val bitrateLimits = mapOf(
            DebridStreamResolution.P2160 to Pair(4.8, 60.0),
            DebridStreamResolution.P1440 to Pair(3.2, 40.0),
            DebridStreamResolution.P1080 to Pair(1.6, 20.0),
            DebridStreamResolution.P720 to Pair(0.8, 10.0),
            DebridStreamResolution.UNKNOWN to Pair(0.0, Double.MAX_VALUE),
        )

        // How much more picture a codec gets from each bit than H.264.
        private val codecGain = mapOf(
            DebridStreamEncode.AV1 to 2.0,
            DebridStreamEncode.HEVC to 1.6,
            DebridStreamEncode.XVID to 0.6,
            DebridStreamEncode.DIVX to 0.6,
        )

        // Upscales, frame-interpolated, camera and cinema copies, samples and trailers.
        private val junkRegex = Regex(
            """\bai[ ._-]?(upscal|lab|enhanc)|upscal|\b60 ?fps\b|\bhd-?cam\b|\bcam\b|\btelesync\b|\bhdts\b|""" +
                """\bdcp\b|dcprip|\bsample\b|\btrailer\b""",
            RegexOption.IGNORE_CASE,
        )
    }
}

private const val FewSeeders = 5.0
private const val EnoughSeeders = 50.0

private val sizeRegex = Regex("""(\d+(?:[.,]\d+)?)\s*(TB|GB|MB|KB|TiB|GiB|MiB|KiB)\b""", RegexOption.IGNORE_CASE)
private val seedersRegex = Regex("""👤\s*(\d+)""")

private fun StreamItem.texts(): List<String> = listOfNotNull(name, title, description)

private fun StreamItem.names(): List<String> = texts() + listOfNotNull(behaviorHints.filename)

/** The size a stream's texts state, as in "💾 1.4 GB". */
internal fun StreamItem.statedSize(): Long? = texts().firstNotNullOfOrNull { sizeRegex.find(it)?.toBytes() }

/** The seeders a torrent stream's texts state, as in "👤 120". */
internal fun StreamItem.statedSeeders(): Int? =
    texts().firstNotNullOfOrNull { seedersRegex.find(it)?.groupValues?.get(1)?.toIntOrNull() }

private fun MatchResult.toBytes(): Long? {
    val value = groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
    val unit = when (groupValues[2].uppercase().first()) {
        'T' -> 1L shl 40
        'G' -> 1L shl 30
        'M' -> 1L shl 20
        else -> 1L shl 10
    }
    return (value * unit).toLong()
}
