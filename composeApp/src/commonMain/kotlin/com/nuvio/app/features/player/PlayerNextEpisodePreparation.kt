package com.nuvio.app.features.player

import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.details.runtimeMinutes
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.p2p.P2pSettingsRepository
import com.nuvio.app.features.p2p.P2pStreamingEngine
import com.nuvio.app.features.p2p.P2pStreamingState
import com.nuvio.app.features.player.skip.PlayerNextEpisodeRules
import com.nuvio.app.features.streams.EpisodeKey
import com.nuvio.app.features.streams.ExpectedRelease
import com.nuvio.app.features.streams.FilenameEpisodeMatcher
import com.nuvio.app.features.streams.FinderOutcome
import com.nuvio.app.features.streams.LinkProbe
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.bestLinkRungs
import com.nuvio.app.features.streams.findBestLink
import com.nuvio.app.features.streams.linkMemory
import com.nuvio.app.features.watching.domain.isShortPlaceholderDuration
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The next episode's link, found while this one plays, and pre-buffered unless it is this episode's own torrent. */
internal data class PreparedNextEpisode(val videoId: String, val stream: StreamItem)

/**
 * Prepares the next episode's link [PrepareLeadMs] before the credits (where the skip data puts them, else
 * [FallbackCreditsMs] before the end), so the next episode starts at once even when the credits are skipped. A pack
 * that holds it and just played this episode well needs nothing more. Otherwise its links race as on the stream
 * screen, and the winner reads [PrebufferSeconds] of video ahead; that also checks a link remembered as proven, which
 * may have degraded. A torrent stream of this episode still downloading is left the line until the credits, so the
 * preparation never stalls it.
 */
internal fun PlayerScreenRuntime.maybePrepareNextEpisode() {
    if (!LinkProbe.isAvailable || nextEpisodePreparedFor == activePlaybackKey) return
    val next = nextEpisodeInfo?.takeIf { it.hasAired } ?: return
    if (!P2pSettingsRepository.uiState.value.p2pEnabled) return
    val durationMs = playbackSnapshot.durationMs
    if (durationMs <= 0L || isShortPlaceholderDuration(durationMs)) return
    val creditsStartMs = skipIntervals
        .filter { it.type in PlayerNextEpisodeRules.OUTRO_SEGMENT_TYPES }
        .minOfOrNull { (it.startTime * 1_000).toLong() }
        ?: (durationMs - FallbackCreditsMs)
    if (playbackSnapshot.positionMs < creditsStartMs - PrepareLeadMs) return
    val episode = playerMetaVideos.firstOrNull { it.id == next.videoId } ?: return
    nextEpisodePreparedFor = activePlaybackKey
    // A downloaded next episode plays from the disk.
    if (DownloadsRepository.findPlayableDownload(parentMetaId, next.season, next.episode, next.videoId) != null) return
    preparedNextEpisode = null
    val currentHash = activeTorrentInfoHash
    val showTitle = title
    nextEpisodePreparationJob?.cancel()
    nextEpisodePreparationJob = scope.launch {
        if (currentHash != null) {
            withTimeoutOrNull((creditsStartMs - playbackSnapshot.positionMs).coerceAtLeast(0L)) {
                P2pStreamingEngine.state.first { it !is P2pStreamingState.Streaming || it.totalProgress >= DownloadedProgress }
            }
        }
        preparedNextEpisode = prepare(episode, currentHash, showTitle)?.let { PreparedNextEpisode(episode.id, it) }
    }
}

private suspend fun PlayerScreenRuntime.prepare(episode: MetaVideo, currentHash: String?, showTitle: String): StreamItem? {
    val season = episode.season ?: return null
    val number = episode.episode ?: return null
    val key = EpisodeKey(season, number)
    // This episode's own torrent holds the next one and delivered all of this one: it is proven again, and its
    // engine is already in the swarm.
    fun ownPack(stream: StreamItem?): StreamItem? {
        val delivered = (P2pStreamingEngine.state.value as? P2pStreamingState.Streaming)
            ?.let { it.totalProgress >= DownloadedProgress } == true
        if (currentHash == null || stream?.p2pInfoHash != currentHash || !delivered) return null
        linkMemory.prove(currentHash)
        return stream
    }
    ownPack(linkMemory.packStream(parentMetaId, key))?.let { return it }
    PlayerStreamsRepository.loadEpisodeStreams(
        type = contentType ?: parentMetaType,
        videoId = episode.id,
        season = season,
        episode = number,
    )
    val streams = withTimeoutOrNull(StreamsWaitMs) {
        PlayerStreamsRepository.episodeStreamsState.first { !it.isAnyLoading && it.groups.isNotEmpty() }
    }?.groups?.flatMap { it.streams } ?: return null
    ownPack(streams.firstOrNull { it.p2pInfoHash == currentHash && it.namesEpisode(key) })?.let { return it }
    val runtimeMinutes = playerMeta?.runtimeMinutes(season, number)
        ?: (playbackSnapshot.durationMs / 60_000L).toInt().takeIf { it > 0 }
    val rungs = bestLinkRungs(streams, runtimeMinutes, ExpectedRelease(showTitle, season = season, episode = number), linkMemory)
    val outcome = findBestLink(
        rungs = rungs,
        memory = linkMemory,
        episode = key,
        onReadings = {},
        trustMemory = false,
        prebufferSeconds = PrebufferSeconds,
    )
    val found = (outcome as? FinderOutcome.Found)?.takeIf { !it.slow } ?: return null
    linkMemory.rememberPack(parentMetaId, found.reading)
    return found.reading.target.stream
}

/**
 * Plays the prepared next episode, handing its pre-buffered pieces to the stream engine first; after the usual
 * countdown when it plays [automatic]ally. False when nothing was prepared for [episode].
 */
internal fun PlayerScreenRuntime.playPreparedNextEpisode(episode: MetaVideo, automatic: Boolean): Boolean {
    val prepared = preparedNextEpisode?.takeIf { it.videoId == episode.id } ?: return false
    preparedNextEpisode = null
    val stream = prepared.stream
    val job = scope.launch {
        if (automatic) {
            nextEpisodeAutoPlaySourceName = stream.behaviorHints.filename ?: stream.streamLabel
            for (second in 3 downTo 1) {
                nextEpisodeAutoPlayCountdown = second
                delay(1_000)
            }
        }
        stream.p2pInfoHash?.let { LinkProbe.adoptPrepared(it) }
        prepareNextEpisodeSubtitles(stream, episode)
        switchToEpisodeStream(stream, episode)
    }
    if (automatic) nextEpisodeAutoPlayJob = job
    return true
}

/** Whether the stream's file names the episode [key]. */
private fun StreamItem.namesEpisode(key: EpisodeKey): Boolean =
    behaviorHints.filename?.let(FilenameEpisodeMatcher::extractSeasonEpisode)?.let { (season, episode) ->
        season == key.season && episode == key.episode
    } == true

// Credits run about a minute and a half where no skip data tells them.
private const val FallbackCreditsMs = 90_000L
private const val PrepareLeadMs = 2 * 60_000L
// Enough to start at once and ride out a slow minute; about 100-250 MB.
private const val PrebufferSeconds = 120
private const val StreamsWaitMs = 30_000L
private const val DownloadedProgress = 0.99f
