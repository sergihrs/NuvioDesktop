package com.nuvio.app.features.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import co.touchlab.kermit.Logger
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.details.runtimeMinutes
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.p2p.P2pSettingsRepository
import com.nuvio.app.features.p2p.P2pStreamingEngine
import com.nuvio.app.features.p2p.P2pStreamingState
import com.nuvio.app.features.p2p.formatP2pSpeed
import com.nuvio.app.features.player.skip.PlayerNextEpisodeRules
import com.nuvio.app.features.streams.BufferProgress
import com.nuvio.app.features.streams.EpisodeKey
import com.nuvio.app.features.streams.ExpectedRelease
import com.nuvio.app.features.streams.FilenameEpisodeMatcher
import com.nuvio.app.features.streams.FinderOutcome
import com.nuvio.app.features.streams.LinkBuffering
import com.nuvio.app.features.streams.LinkPreparing
import com.nuvio.app.features.streams.linkWaitStatus
import com.nuvio.app.features.streams.LinkProbe
import com.nuvio.app.features.streams.LinkProbeTarget
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.bestLinkQueue
import com.nuvio.app.features.streams.findBestLink
import com.nuvio.app.features.streams.linkMemory
import com.nuvio.app.features.streams.noStallShare
import com.nuvio.app.features.watching.domain.isShortPlaceholderDuration
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The next episode's link, found while this one plays, and pre-buffered unless it is this episode's own torrent. */
internal data class PreparedNextEpisode(val videoId: String, val stream: StreamItem)

/** The next episode's link buffering for no stall, as none was fast enough. */
internal data class NextEpisodeBuffering(val videoId: String, val progress: BufferProgress)

/**
 * Prepares the next episode's link [PrepareLeadMs] before the credits (where the skip data puts them, else
 * [FallbackCreditsMs] before the end), so the next episode starts at once even when the credits are skipped. This
 * episode's own torrent, when it holds the next one and passes the same rules as any link, leads and is judged by
 * what the player read from it: its engine is already in the swarm, and it keeps one stream per torrent, so the next
 * file can only be read once this one's stream ends. Otherwise the links of the same queue as a play from the details
 * screen are tried one at a time; the first to pass reads [PrebufferSeconds] of video ahead. With no link passing, the
 * fastest one buffers on until it plays without a stall. A torrent stream of this episode still downloading is left
 * the line until the credits, so the preparation never stalls it.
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
    nextEpisodePlayNow = false
    val currentHash = activeTorrentInfoHash
    val expected = ExpectedRelease(title, playerMeta?.originalTitle, season = next.season, episode = next.episode)
    nextEpisodePreparationJob?.cancel()
    nextEpisodePreparing = episode.id
    nextEpisodePreparationJob = scope.launch {
        try {
            if (currentHash != null) {
                withTimeoutOrNull((creditsStartMs - playbackSnapshot.positionMs).coerceAtLeast(0L)) {
                    P2pStreamingEngine.state.first { it !is P2pStreamingState.Streaming || it.totalProgress >= DownloadedProgress }
                }
            }
            preparedNextEpisode = prepare(episode, currentHash, expected)?.let { PreparedNextEpisode(episode.id, it) }
        } finally {
            nextEpisodePreparing = null
            nextEpisodeBuffering = null
        }
        // "Next episode" came while it was being prepared: it plays now, or the usual search takes over.
        if (showNextEpisodeBuffering) {
            showNextEpisodeBuffering = false
            playNextEpisode()
        }
    }
}

private suspend fun PlayerScreenRuntime.prepare(episode: MetaVideo, currentHash: String?, expected: ExpectedRelease): StreamItem? {
    val season = episode.season ?: return null
    val number = episode.episode ?: return null
    val key = EpisodeKey(season, number)
    PlayerStreamsRepository.loadEpisodeStreams(
        type = contentType ?: parentMetaType,
        videoId = episode.id,
        season = season,
        episode = number,
    )
    val streams = withTimeoutOrNull(StreamsWaitMs) {
        PlayerStreamsRepository.episodeStreamsState.first { !it.isAnyLoading && it.groups.isNotEmpty() }
    }?.groups?.flatMap { it.streams } ?: return null
    val runtimeMinutes = playerMeta?.runtimeMinutes(season, number)
        ?: (playbackSnapshot.durationMs / 60_000L).toInt().takeIf { it > 0 }
    val ownHash = streams.firstOrNull { it.p2pInfoHash == currentHash && it.namesEpisode(key) }?.p2pInfoHash
    val queue = bestLinkQueue(
        streams,
        runtimeMinutes,
        expected,
        linkMemory,
        first = ownHash ?: linkMemory.packStream(parentMetaId, key)?.p2pInfoHash,
    )
    log.i {
        "Next episode S${season}E$number: ${queue.size} links to try" +
            if (ownHash != null && queue.firstOrNull()?.infoHash != ownHash) ", the playing torrent left out" else ""
    }
    queue.firstOrNull()?.takeIf { it.infoHash == ownHash }?.let { own ->
        val streaming = P2pStreamingEngine.state.value as? P2pStreamingState.Streaming
        val keepsUp = streaming != null && ownTorrentKeepsUp(own, streaming.totalProgress, torrentPeakDownloadSpeed)
        log.i {
            "Next episode S${season}E$number from the playing torrent: keepsUp=$keepsUp " +
                "(file ${((streaming?.totalProgress ?: 0f) * 100).toInt()} %, " +
                "peak ${formatP2pSpeed(torrentPeakDownloadSpeed)}, " +
                "now ${formatP2pSpeed(streaming?.downloadSpeed ?: 0L)}, " +
                "needs ${formatP2pSpeed(own.readAheadBitsPerSecond().toLong() / 8)})"
        }
        if (keepsUp) {
            linkMemory.prove(own.infoHash)
            return own.stream
        }
    }
    val outcome = findBestLink(
        queue = queue.filter { it.infoHash != currentHash },
        memory = linkMemory,
        onBuffering = { progress -> nextEpisodeBuffering = NextEpisodeBuffering(episode.id, progress) },
        playNow = { nextEpisodePlayNow },
        prebufferSeconds = PrebufferSeconds,
    )
    log.i { "Next episode S${season}E$number: ${outcome::class.simpleName}" }
    val found = outcome as? FinderOutcome.Found ?: return null
    linkMemory.rememberPack(parentMetaId, found.reading.target, found.reading.episodeFiles)
    return found.reading.target.stream
}

/**
 * Whether the playing torrent carries its next episode [own] once [PrebufferSeconds] of it are read ahead: this
 * episode's file is on disk, or the torrent read at the rate that needs. Its engine reads ahead in bursts and rests
 * between them, so the fastest it read in this playback ([peakBytesPerSecond]) tells what it can give, not its rate at
 * the moment.
 */
internal fun ownTorrentKeepsUp(own: LinkProbeTarget, fileProgress: Float, peakBytesPerSecond: Long): Boolean =
    fileProgress >= DownloadedProgress || peakBytesPerSecond * 8.0 >= own.readAheadBitsPerSecond()

/** The rate that plays [this] to its end without a stall once [PrebufferSeconds] of it are read ahead. */
private fun LinkProbeTarget.readAheadBitsPerSecond(): Double =
    neededBitsPerSecond * noStallShare(PrebufferSeconds.toDouble(), runtimeSeconds)

/**
 * Plays the prepared next episode, or waits for it while it is still being found or buffered; pressed again while
 * it buffers, it plays now. False when nothing is being prepared for [episode].
 */
internal fun PlayerScreenRuntime.playOrAwaitPreparedNextEpisode(episode: MetaVideo, automatic: Boolean): Boolean {
    if (nextEpisodePreparing == episode.id) {
        if (!automatic && showNextEpisodeBuffering && nextEpisodeBuffering?.videoId == episode.id) nextEpisodePlayNow = true
        showNextEpisodeBuffering = true
        return true
    }
    return playPreparedNextEpisode(episode, automatic)
}

/**
 * Over the player while the next episode's link is found or buffers, once "Next episode" came. The desktop player's
 * own controls cover the video instead: its next-episode card shows [nextEpisodeWaitStatus].
 */
@Composable
internal fun PlayerScreenRuntime.NextEpisodeBufferingOverlay() {
    val videoId = nextEpisodePreparing?.takeIf { showNextEpisodeBuffering } ?: return
    val chooseMyself: () -> Unit = {
        nextEpisodePreparationJob?.cancel()
        showNextEpisodeBuffering = false
        playerMetaVideos.firstOrNull { it.id == videoId }?.let { episode ->
            episodeStreamsPanelState = EpisodeStreamsPanelState(showStreams = true, selectedEpisode = episode)
            showEpisodesPanel = true
        }
    }
    Box(
        modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.85f)),
        contentAlignment = Alignment.Center,
    ) {
        val buffering = nextEpisodeBuffering?.takeIf { it.videoId == videoId }
        if (buffering != null) {
            LinkBuffering(buffering.progress, onPlayNow = { nextEpisodePlayNow = true }, onChoose = chooseMyself)
        } else {
            LinkPreparing(onChoose = chooseMyself)
        }
    }
}

/**
 * Plays the prepared next episode, handing its pre-buffered pieces to the stream engine first; after the usual
 * countdown when it plays [automatic]ally. False when nothing was prepared for [episode].
 */
private fun PlayerScreenRuntime.playPreparedNextEpisode(episode: MetaVideo, automatic: Boolean): Boolean {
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

/** What the awaited next episode's link is doing, for the desktop player's next-episode card; null when none is. */
@Composable
internal fun PlayerScreenRuntime.nextEpisodeWaitStatus(): String? {
    val videoId = nextEpisodePreparing?.takeIf { showNextEpisodeBuffering } ?: return null
    return linkWaitStatus(nextEpisodeBuffering?.takeIf { it.videoId == videoId }?.progress)
}

private val log = Logger.withTag("NextEpisodeLink")

// Credits run about a minute and a half where no skip data tells them.
private const val FallbackCreditsMs = 90_000L
private const val PrepareLeadMs = 2 * 60_000L
// Enough to start at once and ride out a slow minute; about 100-250 MB.
private const val PrebufferSeconds = 120
private const val StreamsWaitMs = 30_000L
private const val DownloadedProgress = 0.99f
