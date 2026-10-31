package com.nuvio.app.features.downloads

import com.nuvio.app.features.debrid.DebridStreamEncode
import com.nuvio.app.features.debrid.DebridStreamMetadata
import com.nuvio.app.features.debrid.DebridStreamPreferences
import com.nuvio.app.features.debrid.DebridStreamResolution
import com.nuvio.app.features.streams.FilenameEpisodeMatcher
import com.nuvio.app.features.streams.StreamItem
import kotlin.math.abs

/** One episode of the season a season download plans for. */
internal data class SeasonEpisode(
    val season: Int,
    val episode: Int,
    val isReleased: Boolean,
    // Downloaded, or downloading: a season download leaves it alone.
    val isDownloaded: Boolean,
)

/** How an episode's stream was found from the stream the user picked for another episode. */
internal enum class EpisodeMatch {
    // The user picked it.
    Picked,
    // Another file of the picked torrent.
    SamePack,
    // A stream of the picked stream's binge group.
    SameGroup,
    // A release with the picked one's resolution, release group, codec and about its size.
    SimilarRelease,
}

/** What a season download does with one episode. */
internal sealed interface EpisodePlan {
    val episode: SeasonEpisode

    data class Download(
        override val episode: SeasonEpisode,
        val stream: StreamItem,
        val match: EpisodeMatch,
    ) : EpisodePlan

    data class AlreadyDownloaded(override val episode: SeasonEpisode) : EpisodePlan

    data class NotAired(override val episode: SeasonEpisode) : EpisodePlan

    data class NeedsPick(override val episode: SeasonEpisode) : EpisodePlan
}

/**
 * Finds, for every episode of a season, the stream that continues the one the user picked for one episode:
 * another file of the same torrent, else the next file of the same binge group, else a strictly similar release.
 * Episodes without one need a pick of their own. Specials are never part of a season download.
 */
internal class SeasonDownloadPlanner(episodes: List<SeasonEpisode>) {
    val episodes: List<SeasonEpisode> = episodes.filter { it.season > 0 }.sortedBy { it.episode }

    /** The episodes the season download fetches streams for: released and not downloaded yet. */
    val targets: List<SeasonEpisode> = this.episodes.filter { it.isReleased && !it.isDownloaded }

    private val traits = HashMap<StreamItem, ReleaseTraits>()

    /**
     * The plan of every episode when [picked] is the stream for [pickedEpisode], with the streams fetched so far
     * by episode number; [picks] are the streams the user chose for single episodes, which win.
     */
    fun plan(
        picked: StreamItem,
        pickedEpisode: Int,
        streamsByEpisode: Map<Int, List<StreamItem>>,
        picks: Map<Int, StreamItem> = emptyMap(),
    ): List<EpisodePlan> = episodes.map { episode ->
        when {
            !episode.isReleased -> EpisodePlan.NotAired(episode)
            episode.isDownloaded -> EpisodePlan.AlreadyDownloaded(episode)
            else -> {
                val stream = picks[episode.episode] ?: picked.takeIf { episode.episode == pickedEpisode }
                if (stream != null) {
                    EpisodePlan.Download(episode, stream, EpisodeMatch.Picked)
                } else {
                    match(picked, pickedEpisode, episode, streamsByEpisode[episode.episode].orEmpty())
                        ?.let { (match, kind) -> EpisodePlan.Download(episode, match, kind) }
                        ?: EpisodePlan.NeedsPick(episode)
                }
            }
        }
    }

    /** How many of the [targets] [picked] gets a stream for. */
    fun coverage(picked: StreamItem, pickedEpisode: Int, streamsByEpisode: Map<Int, List<StreamItem>>): Int =
        targets.count { target ->
            target.episode == pickedEpisode ||
                match(picked, pickedEpisode, target, streamsByEpisode[target.episode].orEmpty()) != null
        }

    private fun match(
        picked: StreamItem,
        pickedEpisode: Int,
        target: SeasonEpisode,
        candidates: List<StreamItem>,
    ): Pair<StreamItem, EpisodeMatch>? {
        // A stream named for another episode is never this one's, whatever else it shares with the pick.
        val fitting = candidates.filter { traitsOf(it).episodeCode.fits(target, required = false) }
        return samePack(picked, target, fitting)?.let { it to EpisodeMatch.SamePack }
            ?: sameGroup(picked, pickedEpisode, target, fitting)?.let { it to EpisodeMatch.SameGroup }
            ?: similarRelease(picked, fitting)?.let { it to EpisodeMatch.SimilarRelease }
    }

    private fun samePack(picked: StreamItem, target: SeasonEpisode, candidates: List<StreamItem>): StreamItem? {
        val infoHash = picked.p2pInfoHash ?: return null
        return candidates.firstOrNull { candidate ->
            candidate.p2pInfoHash.equals(infoHash, ignoreCase = true) &&
                candidate.p2pFileIdx != null &&
                traitsOf(candidate).episodeCode.fits(target, required = true)
        }
    }

    private fun sameGroup(
        picked: StreamItem,
        pickedEpisode: Int,
        target: SeasonEpisode,
        candidates: List<StreamItem>,
    ): StreamItem? {
        val bingeGroup = picked.behaviorHints.bingeGroup?.takeIf { it.isNotBlank() } ?: return null
        val group = candidates.filter { it.behaviorHints.bingeGroup == bingeGroup }
        val expectedFilename = picked.behaviorHints.filename?.let { filename ->
            FilenameEpisodeMatcher.buildNextFilename(filename, target.season, pickedEpisode, target.season, target.episode)
        }
        group.firstOrNull { FilenameEpisodeMatcher.matches(it.behaviorHints.filename, expectedFilename) }
            ?.let { return it }
        val size = traitsOf(picked).size ?: return group.firstOrNull()
        return group.minByOrNull { candidate -> traitsOf(candidate).size?.let { abs(it - size) } ?: Long.MAX_VALUE }
    }

    private fun similarRelease(picked: StreamItem, candidates: List<StreamItem>): StreamItem? {
        val release = traitsOf(picked)
        if (release.resolution == DebridStreamResolution.UNKNOWN || release.releaseGroup == null) return null
        val size = release.size ?: return null
        return candidates
            .filter { candidate ->
                val other = traitsOf(candidate)
                val otherSize = other.size ?: return@filter false
                other.resolution == release.resolution &&
                    other.releaseGroup.equals(release.releaseGroup, ignoreCase = true) &&
                    other.encode == release.encode &&
                    otherSize >= size / 2 && otherSize <= size * 2
            }
            .maxByOrNull { traitsOf(it).seeders ?: 0 }
    }

    private fun traitsOf(stream: StreamItem): ReleaseTraits = traits.getOrPut(stream) { ReleaseTraits.of(stream) }
}

/** What tells one release and episode from another, read from a stream's texts. */
private data class ReleaseTraits(
    val episodeCode: Pair<Int?, Int>?,
    val resolution: DebridStreamResolution,
    val encode: DebridStreamEncode,
    val releaseGroup: String?,
    val size: Long?,
    val seeders: Int?,
) {
    companion object {
        private val sizeRegex = Regex("""(\d+(?:[.,]\d+)?)\s*(TB|GB|MB|KB|TiB|GiB|MiB|KiB)\b""", RegexOption.IGNORE_CASE)
        private val seedersRegex = Regex("""👤\s*(\d+)""")
        // The group a scene-style name ends in, as in "...H.265-GROUP.mkv".
        private val trailingGroupRegex = Regex("""-([A-Za-z0-9]{2,20})$""")
        private val extensionRegex = Regex("""\.(mkv|mp4|avi|m4v|ts|webm)$""", RegexOption.IGNORE_CASE)

        fun of(stream: StreamItem): ReleaseTraits {
            val facts = DebridStreamMetadata.facts(stream, DebridStreamPreferences())
            val texts = stream.texts()
            val names = stream.releaseNames()
            return ReleaseTraits(
                // The season and episode it names, as in "S02E03" or "2x03", from its filename or else its title.
                episodeCode = names.firstNotNullOfOrNull { FilenameEpisodeMatcher.extractSeasonEpisode(it) },
                resolution = facts.resolution,
                encode = facts.encode,
                // The facts' own release group comes from a scan of all texts, which reads "WEB-DL" as group "DL":
                // too loose to call two releases the same.
                releaseGroup = stream.clientResolve?.stream?.raw?.parsed?.group?.takeIf { it.isNotBlank() }
                    ?: names.firstNotNullOfOrNull { name ->
                        trailingGroupRegex.find(name.replace(extensionRegex, ""))?.groupValues?.get(1)
                    },
                size = facts.size ?: texts.firstNotNullOfOrNull { sizeRegex.find(it)?.toBytes() },
                seeders = texts.firstNotNullOfOrNull { seedersRegex.find(it)?.groupValues?.get(1)?.toIntOrNull() },
            )
        }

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
    }
}

private fun StreamItem.texts(): List<String> = listOfNotNull(name, title, description)

/** The file and release names a stream carries: its filename first, then each line of its title. */
private fun StreamItem.releaseNames(): List<String> =
    listOfNotNull(behaviorHints.filename, clientResolve?.filename) +
        texts().flatMap { it.lines() }.map { it.trim() }.filter { it.isNotEmpty() }

/** Whether a stream naming this code can be [target]'s; a stream naming none fits unless a code is [required]. */
private fun Pair<Int?, Int>?.fits(target: SeasonEpisode, required: Boolean): Boolean {
    if (this == null) return !required
    val (season, episode) = this
    return (season == null || season == target.season) && episode == target.episode
}
