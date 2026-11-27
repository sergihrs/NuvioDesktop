package com.nuvio.app.features.player.skip

import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface SkipIntervalLookup {
    data class Imdb(val imdbId: String, val season: Int, val episode: Int) : SkipIntervalLookup
    data class Mal(val malId: String, val episode: Int) : SkipIntervalLookup
    data class Kitsu(val kitsuId: String, val episode: Int) : SkipIntervalLookup
}

internal fun resolveSkipIntervalLookup(
    videoId: String?,
    season: Int?,
    episode: Int?,
): SkipIntervalLookup? {
    val normalizedId = videoId?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val parts = normalizedId.split(':')

    return when {
        normalizedId.startsWith("mal:", ignoreCase = true) -> {
            val malId = parts.getOrNull(1)?.takeIf(String::isNotBlank) ?: return null
            val embeddedEpisode = parts.takeIf { it.size >= 3 }?.lastOrNull()?.toIntOrNull()
            val resolvedEpisode = episode ?: embeddedEpisode ?: return null
            SkipIntervalLookup.Mal(malId = malId, episode = resolvedEpisode)
        }

        normalizedId.startsWith("kitsu:", ignoreCase = true) -> {
            val kitsuId = parts.getOrNull(1)?.takeIf(String::isNotBlank) ?: return null
            val embeddedEpisode = parts.takeIf { it.size >= 3 }?.lastOrNull()?.toIntOrNull()
            val resolvedEpisode = episode ?: embeddedEpisode ?: return null
            SkipIntervalLookup.Kitsu(kitsuId = kitsuId, episode = resolvedEpisode)
        }

        parts.firstOrNull()?.startsWith("tt", ignoreCase = true) == true -> {
            val resolvedSeason = season ?: parts.getOrNull(1)?.toIntOrNull() ?: return null
            val resolvedEpisode = episode ?: parts.getOrNull(2)?.toIntOrNull() ?: return null
            SkipIntervalLookup.Imdb(
                imdbId = parts.first(),
                season = resolvedSeason,
                episode = resolvedEpisode,
            )
        }

        else -> null
    }
}

/**
 * The skip intervals [lookup] finds, or null when no try answers in time. Each try that times out is followed by one
 * with twice the time: a slow connection (cold, or busy with a torrent) would otherwise leave the whole episode without
 * skip data, and so without the next-episode card at the outro.
 */
internal suspend fun resolveSkipIntervals(lookup: suspend () -> List<SkipInterval>): List<SkipInterval>? {
    var timeoutMs = FIRST_TRY_TIMEOUT_MS
    repeat(TRIES) {
        withTimeoutOrNull(timeoutMs) { lookup() }?.let { return it }
        timeoutMs *= 2
    }
    return null
}

private const val FIRST_TRY_TIMEOUT_MS = 4_000L
private const val TRIES = 3
