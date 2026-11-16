package com.nuvio.app.features.streams

import androidx.compose.runtime.compositionLocalOf
import com.nuvio.app.features.debrid.DebridStreamEncode
import com.nuvio.app.features.debrid.DebridStreamFacts
import com.nuvio.app.features.debrid.DebridStreamMetadata
import com.nuvio.app.features.debrid.DebridStreamPreferences
import com.nuvio.app.features.debrid.DebridStreamResolution
import kotlin.math.ceil
import kotlin.math.floor

/** The runtime in minutes of what the stream list is for, which tells how well each stream is compressed. */
internal val LocalStreamRuntimeMinutes = compositionLocalOf<Int?> { null }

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
 * expected ones. Only streams [among] accepts can be recommended. Nothing is recommended without [runtimeMinutes],
 * nor for a resolution where no stream qualifies.
 */
internal fun recommendStreams(
    streams: List<StreamItem>,
    runtimeMinutes: Int?,
    among: (StreamItem) -> Boolean = { true },
): StreamRecommendation {
    val ranking = ranking(streams, runtimeMinutes, among)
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
    among: (StreamItem) -> Boolean = { true },
): Map<DebridStreamResolution, List<RankedStream>> = ranking(streams, runtimeMinutes, among)?.byResolution.orEmpty()

private class Ranking(
    val facts: Map<StreamItem, DebridStreamFacts>,
    val byResolution: Map<DebridStreamResolution, List<RankedStream>>,
)

private fun ranking(
    streams: List<StreamItem>,
    runtimeMinutes: Int?,
    among: (StreamItem) -> Boolean,
): Ranking? {
    if (runtimeMinutes == null || runtimeMinutes <= 0) return null
    val seeders = streams.mapNotNull { it.statedSeeders() }.sorted()
    if (seeders.isEmpty()) return null
    val minSeeders = minSeeders(seeders)
    val facts = streams.associateWith { DebridStreamMetadata.facts(it, DebridStreamPreferences()) }
    val byResolution = streams
        .filter(among)
        .mapNotNull { stream -> RankedStream.of(stream, facts.getValue(stream), runtimeMinutes) }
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
 * Smallest first among the streams with at least half the best one's seeders, then the rest by seeders; bloated ones
 * only after all others.
 */
private fun rank(candidates: List<RankedStream>): List<RankedStream> {
    val (bloated, preferred) = candidates.partition { it.bloated }
    return rankBySize(preferred) + rankBySize(bloated)
}

private fun rankBySize(candidates: List<RankedStream>): List<RankedStream> {
    if (candidates.isEmpty()) return candidates
    val mostSeeders = candidates.maxOf { it.seeders }
    val (wellSeeded, thinner) = candidates.partition { it.seeders * 2 >= mostSeeders }
    return wellSeeded.sortedWith(compareBy<RankedStream> { it.size }.thenByDescending { it.seeders }) +
        thinner.sortedByDescending { it.seeders }
}

/**
 * A stream that can be recommended: it states its seeders and size, and is a sound encode of a known resolution.
 * Playing it takes [bitsPerSecond], its size over the runtime.
 */
internal class RankedStream private constructor(
    val stream: StreamItem,
    val resolution: DebridStreamResolution,
    val seeders: Int,
    val size: Long,
    val bitsPerSecond: Double,
    val bloated: Boolean,
) {
    companion object {
        fun of(stream: StreamItem, facts: DebridStreamFacts, runtimeMinutes: Int): RankedStream? {
            val seeders = stream.statedSeeders() ?: return null
            val size = facts.size ?: stream.statedSize() ?: return null
            val (starved, remux) = bitrateLimits[facts.resolution] ?: return null
            if (stream.names().any { junkRegex.containsMatchIn(it) }) return null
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
            )
        }

        // H.264-equivalent Mbit/s: below the first the picture breaks up, above the second it is about a remux. The
        // 1080p floor sits a fifth under a 10-bit x265 re-encode (2.1 by its size and runtime) that scored VMAF 93,
        // lowest frame 87, against its WEB-DL source (2026-11-04); the remux limits for 2160p and 1080p are from 1325
        // real streams (2026-10-31); the other resolutions are scaled from those.
        private val bitrateLimits = mapOf(
            DebridStreamResolution.P2160 to Pair(4.8, 60.0),
            DebridStreamResolution.P1440 to Pair(3.2, 40.0),
            DebridStreamResolution.P1080 to Pair(1.6, 20.0),
            DebridStreamResolution.P720 to Pair(0.8, 10.0),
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
