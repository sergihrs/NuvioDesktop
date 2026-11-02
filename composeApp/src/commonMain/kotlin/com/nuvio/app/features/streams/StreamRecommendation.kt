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
 * with far fewer seeders than the list's usual ones are left out; of the rest, the encodes with the healthiest
 * bitrate for their resolution count, and of those, the smallest one about as well seeded as the best. The audio and
 * subtitles are left to the swarm: names rarely tell them, and a well-seeded release usually has the expected ones.
 * Only streams [among] accepts can be recommended. Nothing is recommended without [runtimeMinutes], nor for a
 * resolution where no stream qualifies.
 */
internal fun recommendStreams(
    streams: List<StreamItem>,
    runtimeMinutes: Int?,
    among: (StreamItem) -> Boolean = { true },
): StreamRecommendation {
    val none = StreamRecommendation(streams, emptySet())
    if (runtimeMinutes == null || runtimeMinutes <= 0) return none
    val seeders = streams.mapNotNull { it.statedSeeders() }.sorted()
    if (seeders.isEmpty()) return none
    val minSeeders = minSeeders(seeders)
    val facts = streams.associateWith { DebridStreamMetadata.facts(it, DebridStreamPreferences()) }
    val picks = streams
        .filter(among)
        .mapNotNull { stream -> Candidate.of(stream, facts.getValue(stream), runtimeMinutes) }
        .filter { it.seeders >= minSeeders }
        .groupBy { it.resolution }
        .mapValues { (_, candidates) -> pick(candidates).stream }
    if (picks.isEmpty()) return none

    val placed = HashSet<DebridStreamResolution>()
    val ordered = buildList {
        streams.forEach { stream ->
            val resolution = facts.getValue(stream).resolution
            val pick = picks[resolution]
            if (pick != null && placed.add(resolution)) add(pick)
            if (stream !== pick) add(stream)
        }
    }
    return StreamRecommendation(ordered, picks.values.toSet())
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

/** The healthiest band first; within it, of the streams with at least half the best one's seeders, the smallest. */
private fun pick(candidates: List<Candidate>): Candidate {
    val band = candidates.minOf { it.band }
    val inBand = candidates.filter { it.band == band }
    val mostSeeders = inBand.maxOf { it.seeders }
    return inBand
        .filter { it.seeders * 2 >= mostSeeders }
        .minWith(compareBy<Candidate> { it.size }.thenByDescending { it.seeders })
}

/** How a stream's bitrate suits its resolution, the preferred first. */
private enum class Band { Comfortable, Lean, Bloated }

/** A stream that can be recommended: it states its seeders and size, and is a sound encode of a known resolution. */
private class Candidate(
    val stream: StreamItem,
    val resolution: DebridStreamResolution,
    val seeders: Int,
    val size: Long,
    val band: Band,
) {
    companion object {
        fun of(stream: StreamItem, facts: DebridStreamFacts, runtimeMinutes: Int): Candidate? {
            val seeders = stream.statedSeeders() ?: return null
            val size = facts.size ?: stream.statedSize() ?: return null
            val (starved, comfortable, bloated) = bitrateLimits[facts.resolution] ?: return null
            if (stream.names().any { junkRegex.containsMatchIn(it) }) return null
            val megabitsPerSecond = size * 8.0 / (runtimeMinutes * 60) / 1_000_000
            val h264Equivalent = megabitsPerSecond * (codecGain[facts.encode] ?: 1.0)
            val band = when {
                h264Equivalent < starved -> return null
                h264Equivalent < comfortable -> Band.Lean
                h264Equivalent > bloated -> Band.Bloated
                else -> Band.Comfortable
            }
            return Candidate(stream, facts.resolution, seeders, size, band)
        }

        // H.264-equivalent Mbit/s: below the first the picture breaks up, from the second an encode looks good, above
        // the third it is about a remux. 2160p and 1080p from 1325 real streams (2026-10-31), the others in between.
        private val bitrateLimits = mapOf(
            DebridStreamResolution.P2160 to Triple(12.0, 18.0, 60.0),
            DebridStreamResolution.P1440 to Triple(8.0, 12.0, 40.0),
            DebridStreamResolution.P1080 to Triple(4.0, 6.0, 20.0),
            DebridStreamResolution.P720 to Triple(2.0, 3.0, 10.0),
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
