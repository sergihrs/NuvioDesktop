package com.nuvio.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import co.touchlab.kermit.Logger
import com.nuvio.app.core.ui.NuvioLoadingIndicator
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.debrid.DirectDebridPlayableResult
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.debrid.toastMessage
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.runtimeMinutes
import com.nuvio.app.features.p2p.P2pConsentDialog
import com.nuvio.app.features.p2p.P2pSettingsRepository
import com.nuvio.app.features.player.PlayerLaunch
import com.nuvio.app.features.player.PlayerLaunchStore
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.player.SubtitleVideoParams
import com.nuvio.app.features.player.resolveContentLanguage
import com.nuvio.app.features.player.sanitizePlaybackHeaders
import com.nuvio.app.features.player.sanitizePlaybackResponseHeaders
import com.nuvio.app.features.player.toSubtitleVideoParams
import com.nuvio.app.features.servers.ServerPlayback
import com.nuvio.app.features.servers.serverPlaybackMessage
import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamLaunchStore
import com.nuvio.app.features.streams.StreamLinkCacheRepository
import com.nuvio.app.features.streams.StreamsRepository
import com.nuvio.app.features.streams.StreamsScreen
import com.nuvio.app.features.streams.shouldShowAutoPlayLoading
import com.nuvio.app.features.streams.shouldUseLandscapeAutoPlayLoading
import com.nuvio.app.features.streams.StreamsUiState
import com.nuvio.app.features.streams.YouTubeStreamResolver
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.navigation.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.getString
import androidx.compose.runtime.CompositionLocalProvider
import com.nuvio.app.features.party.PartyRepository
import com.nuvio.app.features.party.matches
import com.nuvio.app.features.party.partyMediaKey
import com.nuvio.app.features.streams.LocalSharedStream
import com.nuvio.app.features.streams.LocalStreamHighlight
import com.nuvio.app.features.streams.LocalStreamRuntimeMinutes
import com.nuvio.app.features.streams.EpisodeKey
import com.nuvio.app.features.streams.ExpectedRelease
import com.nuvio.app.features.streams.LinkProbe
import com.nuvio.app.features.streams.LinkProbeTarget
import com.nuvio.app.features.streams.LocalExpectedRelease
import com.nuvio.app.features.streams.bestLinkQueue
import com.nuvio.app.features.streams.linkMemory
import com.nuvio.app.features.streams.resolveStreamResumeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.nuvio.app.features.streams.SharedStream

private data class PendingP2pStreamOpen(
    val stream: StreamItem,
    val resumePositionMs: Long?,
    val resumeProgressFraction: Float?,
    val forceExternal: Boolean,
    val forceInternal: Boolean,
    val isAutoPlay: Boolean,
)

@Composable
internal fun StreamDestination(
    route: StreamRoute,
    navController: NuvioNavigator,
    p2pEnabled: Boolean,
    openExternalPlayback: suspend (PlayerLaunch) -> Boolean,
    openExternalStreamUrl: (String) -> Boolean,
    onLandscapeLoadingChanged: (Boolean) -> Unit,
) {
    val onBack = rememberGuardedPopBackStack(navController, route)
    val launch = remember(route.launchId) {
        StreamLaunchStore.get(route.launchId)
    }
    if (launch == null) {
        LaunchedEffect(route.launchId) {
            onBack()
        }
        return
    }
    val pauseDescription = launch.pauseDescription
    val streamRouteScope = rememberCoroutineScope()
    var autoPlayNavigationStarted by remember(route.launchId) { mutableStateOf(false) }
    var resolvingDebridStream by rememberSaveable(route.launchId) { mutableStateOf(false) }
    var resolvingYouTubeStream by rememberSaveable(route.launchId) { mutableStateOf(false) }
    var preparingServerStream by remember(route.launchId) { mutableStateOf(false) }
    var pendingP2pStreamOpen by remember { mutableStateOf<PendingP2pStreamOpen?>(null) }
    // Play goes straight to the player, which tries the best torrent links in place; the list shows only when there
    // is none to try, or when the user came to pick one.
    var findingLink by remember(route.launchId) {
        mutableStateOf(
            !launch.manualSelection && LinkProbe.isAvailable && P2pSettingsRepository.isVisible && p2pEnabled,
        )
    }
    // The show's pack or the link played last time: tried first when the list has it and it passes the same rules.
    var rememberedLink by remember(route.launchId) { mutableStateOf<String?>(null) }
    val shouldResolveEpisodeVideoId =
        launch.parentMetaId != null &&
            launch.seasonNumber != null &&
            launch.episodeNumber != null
    var effectiveVideoId by rememberSaveable(
        launch.videoId,
        launch.parentMetaId,
        launch.seasonNumber,
        launch.episodeNumber,
    ) {
        mutableStateOf(launch.videoId)
    }
    var hasResolvedVideoId by rememberSaveable(
        launch.videoId,
        launch.parentMetaId,
        launch.seasonNumber,
        launch.episodeNumber,
    ) {
        mutableStateOf(!shouldResolveEpisodeVideoId)
    }

    LaunchedEffect(
        launch.videoId,
        launch.parentMetaId,
        launch.parentMetaType,
        launch.type,
        launch.seasonNumber,
        launch.episodeNumber,
    ) {
        effectiveVideoId = launch.videoId
        if (!shouldResolveEpisodeVideoId) {
            hasResolvedVideoId = true
            return@LaunchedEffect
        }

        hasResolvedVideoId = false
        val metaType = launch.parentMetaType ?: launch.type
        val metaId = launch.parentMetaId ?: return@LaunchedEffect
        val resolvedVideoId = runCatching {
            MetaDetailsRepository.fetch(metaType, metaId)
        }.getOrNull()
            ?.videos
            ?.firstOrNull { video ->
                video.season == launch.seasonNumber &&
                    video.episode == launch.episodeNumber
            }
            ?.id
            ?.takeIf { it.isNotBlank() }

        effectiveVideoId = resolvedVideoId ?: launch.videoId
        hasResolvedVideoId = true
    }

    val playerSettings by PlayerSettingsRepository.uiState.collectAsStateWithLifecycle()

    fun p2pSentinelUrl(infoHash: String, fileIdx: Int?): String =
        "torrent://$infoHash${fileIdx?.let { "?index=$it" }.orEmpty()}"

    fun resolveLaunchContentLanguage(fallbackLanguage: String? = null): String? {
        val meta = MetaDetailsRepository.peek(
            type = launch.parentMetaType ?: launch.type,
            id = launch.parentMetaId ?: effectiveVideoId,
        )
        return resolveContentLanguage(
            language = meta?.language?.takeIf { it.isNotBlank() } ?: fallbackLanguage,
            country = meta?.country,
        )
    }

    suspend fun serverResumePositionMs(stream: StreamItem): Long? {
        if (stream.serverTarget == null || launch.startFromBeginning) return null
        val saved = WatchProgressRepository.progressForVideo(
            videoId = effectiveVideoId,
            parentMetaId = launch.parentMetaId,
            seasonNumber = launch.seasonNumber,
            episodeNumber = launch.episodeNumber,
        )
        return ServerPlayback.newerResumePositionMs(stream.playableDirectUrl, saved?.lastUpdatedEpochMs)
    }

    fun openP2pStream(
        stream: StreamItem,
        resolvedResumePositionMs: Long?,
        resolvedResumeProgressFraction: Float?,
        replaceStreamRoute: Boolean,
        linkTries: List<LinkProbeTarget> = emptyList(),
    ) {
        val infoHash = stream.p2pInfoHash ?: return
        val sentinelUrl = p2pSentinelUrl(infoHash, stream.p2pFileIdx)
        if (playerSettings.streamReuseLastLinkEnabled) {
            val cacheKey = StreamLinkCacheRepository.contentKey(
                type = launch.type,
                videoId = effectiveVideoId,
                parentMetaId = launch.parentMetaId,
                season = launch.seasonNumber,
                episode = launch.episodeNumber,
            )
            StreamLinkCacheRepository.save(
                contentKey = cacheKey,
                url = "",
                streamName = stream.streamLabel,
                addonName = stream.addonName,
                addonId = stream.addonId,
                requestHeaders = emptyMap(),
                responseHeaders = emptyMap(),
                filename = stream.behaviorHints.filename,
                videoSize = stream.behaviorHints.videoSize,
                infoHash = infoHash,
                fileIdx = stream.p2pFileIdx,
                sources = stream.sources,
                bingeGroup = stream.behaviorHints.bingeGroup,
                contentLanguage = resolveLaunchContentLanguage(),
            )
        }
        val playerLaunch = PlayerLaunch(
            profileId = launch.profileId,
            title = launch.title,
            sourceUrl = sentinelUrl,
            sourceHeaders = emptyMap(),
            sourceResponseHeaders = emptyMap(),
            streamType = stream.streamType,
            logo = launch.logo,
            poster = launch.poster,
            background = launch.background,
            seasonNumber = launch.seasonNumber,
            episodeNumber = launch.episodeNumber,
            episodeTitle = launch.episodeTitle,
            episodeThumbnail = launch.episodeThumbnail,
            streamTitle = stream.streamLabel,
            streamSubtitle = stream.streamSubtitle,
            bingeGroup = stream.behaviorHints.bingeGroup,
            subtitleVideoParams = stream.behaviorHints.toSubtitleVideoParams(),
            pauseDescription = pauseDescription,
            providerName = stream.addonName,
            providerAddonId = stream.addonId,
            contentType = launch.type,
            videoId = effectiveVideoId,
            parentMetaId = launch.parentMetaId ?: effectiveVideoId,
            parentMetaType = launch.parentMetaType ?: launch.type,
            torrentInfoHash = infoHash,
            torrentFileIdx = stream.p2pFileIdx,
            torrentFilename = stream.behaviorHints.filename,
            torrentTrackers = stream.p2pTrackers,
            initialPositionMs = resolvedResumePositionMs ?: 0L,
            initialProgressFraction = resolvedResumeProgressFraction,
            contentLanguage = resolveLaunchContentLanguage(),
            sourceFilename = stream.behaviorHints.filename,
            stream = stream,
            linkTries = linkTries,
        )

        autoPlayNavigationStarted = replaceStreamRoute
        val launchId = PlayerLaunchStore.put(playerLaunch)
        StreamsRepository.cancelLoading()
        navController.navigate(PlayerRoute(launchId = launchId, title = playerLaunch.title)) {
            if (replaceStreamRoute) {
                popUpTo<StreamRoute> { inclusive = true }
            }
        }
    }

    fun requestOrOpenP2pStream(
        stream: StreamItem,
        resolvedResumePositionMs: Long?,
        resolvedResumeProgressFraction: Float?,
        forceExternal: Boolean,
        forceInternal: Boolean,
        isAutoPlay: Boolean,
    ) {
        if (stream.p2pInfoHash == null) {
            if (isAutoPlay) StreamsRepository.skipAutoPlayStream(stream)
            return
        }
        if (!P2pSettingsRepository.isVisible) {
            if (isAutoPlay) StreamsRepository.skipAutoPlayStream(stream)
            return
        }
        if (!p2pEnabled) {
            pendingP2pStreamOpen = PendingP2pStreamOpen(
                stream = stream,
                resumePositionMs = resolvedResumePositionMs,
                resumeProgressFraction = resolvedResumeProgressFraction,
                forceExternal = forceExternal,
                forceInternal = forceInternal,
                isAutoPlay = isAutoPlay,
            )
            return
        }
        openP2pStream(
            stream = stream,
            resolvedResumePositionMs = resolvedResumePositionMs,
            resolvedResumeProgressFraction = resolvedResumeProgressFraction,
            replaceStreamRoute = isAutoPlay,
        )
    }

    var reuseHandled by rememberSaveable(launch.videoId, effectiveVideoId) { mutableStateOf(false) }
    var reuseNavigated by remember { mutableStateOf(false) }
    LaunchedEffect(effectiveVideoId, hasResolvedVideoId, playerSettings.streamReuseLastLinkEnabled, launch.manualSelection) {
        if (!hasResolvedVideoId) return@LaunchedEffect
        if (reuseHandled) return@LaunchedEffect
        reuseHandled = true
        if (launch.manualSelection) return@LaunchedEffect
        val season = launch.seasonNumber
        val episode = launch.episodeNumber
        if (findingLink && season != null && episode != null) {
            rememberedLink = linkMemory.packStream(launch.parentMetaId ?: effectiveVideoId, EpisodeKey(season, episode))
                ?.p2pInfoHash
        }
        if (!playerSettings.streamReuseLastLinkEnabled) return@LaunchedEffect
        val cacheKey = StreamLinkCacheRepository.contentKey(
            type = launch.type,
            videoId = effectiveVideoId,
            parentMetaId = launch.parentMetaId,
            season = launch.seasonNumber,
            episode = launch.episodeNumber,
        )
        val maxAgeMs = playerSettings.streamReuseLastLinkCacheHours * 60L * 60L * 1000L
        val cached = StreamLinkCacheRepository.getValid(cacheKey, maxAgeMs)
        if (cached != null) {
            if (cached.url.isBlank() && !cached.infoHash.isNullOrBlank() && findingLink) {
                rememberedLink = rememberedLink ?: cached.infoHash
                return@LaunchedEffect
            }
            if (cached.url.isBlank() && !cached.infoHash.isNullOrBlank()) {
                val cachedStream = StreamItem(
                    name = cached.streamName,
                    url = null,
                    infoHash = cached.infoHash,
                    fileIdx = cached.fileIdx,
                    sources = cached.sources,
                    addonName = cached.addonName,
                    addonId = cached.addonId,
                    behaviorHints = StreamBehaviorHints(
                        filename = cached.filename,
                        videoSize = cached.videoSize,
                        bingeGroup = cached.bingeGroup,
                    ),
                )
                requestOrOpenP2pStream(
                    stream = cachedStream,
                    resolvedResumePositionMs = launch.resumePositionMs,
                    resolvedResumeProgressFraction = launch.resumeProgressFraction,
                    forceExternal = false,
                    forceInternal = true,
                    isAutoPlay = true,
                )
                reuseNavigated = true
                return@LaunchedEffect
            }
            val playerLaunch = PlayerLaunch(
                profileId = launch.profileId,
                title = launch.title,
                sourceUrl = cached.url,
                sourceHeaders = sanitizePlaybackHeaders(cached.requestHeaders),
                sourceResponseHeaders = sanitizePlaybackResponseHeaders(cached.responseHeaders),
                externalSubtitles = emptyList(),
                streamType = cached.streamType,
                logo = launch.logo,
                poster = launch.poster,
                background = launch.background,
                seasonNumber = launch.seasonNumber,
                episodeNumber = launch.episodeNumber,
                episodeTitle = launch.episodeTitle,
                episodeThumbnail = launch.episodeThumbnail,
                streamTitle = cached.streamName,
                streamSubtitle = null,
                bingeGroup = cached.bingeGroup,
                subtitleVideoParams = SubtitleVideoParams(
                    videoSize = cached.videoSize,
                    filename = cached.filename,
                ).normalized(),
                pauseDescription = pauseDescription,
                providerName = cached.addonName,
                providerAddonId = cached.addonId,
                contentType = launch.type,
                videoId = effectiveVideoId,
                parentMetaId = launch.parentMetaId ?: effectiveVideoId,
                parentMetaType = launch.parentMetaType ?: launch.type,
                initialPositionMs = launch.resumePositionMs ?: 0L,
                initialProgressFraction = launch.resumeProgressFraction,
                contentLanguage = resolveLaunchContentLanguage(cached.contentLanguage),
                sourceFilename = cached.filename,
                stream = StreamItem(
                    name = cached.streamName,
                    url = cached.url,
                    addonName = cached.addonName,
                    addonId = cached.addonId,
                    streamType = cached.streamType,
                    behaviorHints = StreamBehaviorHints(
                        filename = cached.filename,
                        videoSize = cached.videoSize,
                        bingeGroup = cached.bingeGroup,
                    ),
                ),
            )
            if (externalPlayerSupported && playerSettings.externalPlayerEnabled) {
                openExternalPlayback(playerLaunch)
                StreamsRepository.cancelLoading()
                StreamsRepository.setOverlayVisible(false)
                reuseNavigated = true
                return@LaunchedEffect
            }
            StreamsRepository.clear()
            reuseNavigated = true
            autoPlayNavigationStarted = true
            val launchId = PlayerLaunchStore.put(playerLaunch)
            navController.navigate(PlayerRoute(launchId = launchId, title = playerLaunch.title)) {
                popUpTo<StreamRoute> { inclusive = true }
            }
        }
    }

    val streamsUiState by StreamsRepository.uiState.collectAsStateWithLifecycle()
    val expectedStreamsRequestToken = StreamsRepository.requestToken(
        type = launch.type,
        videoId = effectiveVideoId,
        season = launch.seasonNumber,
        episode = launch.episodeNumber,
        manualSelection = launch.manualSelection,
    )
    val showLoadingScreen = autoPlayNavigationStarted || findingLink || resolvingDebridStream || resolvingYouTubeStream || preparingServerStream || streamsUiState.shouldShowAutoPlayLoading(
        expectedRequestToken = expectedStreamsRequestToken,
        settings = playerSettings,
        manualSelection = launch.manualSelection,
    )
    val useLandscapeLoading = autoPlayNavigationStarted || streamsUiState.shouldUseLandscapeAutoPlayLoading(
        expectedRequestToken = expectedStreamsRequestToken,
        settings = playerSettings,
        manualSelection = launch.manualSelection,
    )
    SideEffect { onLandscapeLoadingChanged(useLandscapeLoading) }
    var autoPlayHandled by rememberSaveable(launch.videoId, effectiveVideoId) { mutableStateOf(false) }
    LaunchedEffect(
        streamsUiState.autoPlayStream,
        streamsUiState.requestToken,
        expectedStreamsRequestToken,
        reuseHandled,
        launch.manualSelection,
        findingLink,
    ) {
        if (!reuseHandled) return@LaunchedEffect
        if (launch.manualSelection) return@LaunchedEffect
        if (findingLink) return@LaunchedEffect
        if (reuseNavigated) return@LaunchedEffect
        if (autoPlayHandled) return@LaunchedEffect
        if (streamsUiState.requestToken != expectedStreamsRequestToken) return@LaunchedEffect
        val selectedStream = streamsUiState.autoPlayStream ?: return@LaunchedEffect
        val stream = if (selectedStream.needsServerPreparation) {
            StreamsRepository.setOverlayVisible(true, getString(Res.string.player_loading_preparing))
            runCatching { ServerPlayback.prepare(selectedStream) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrElse { error ->
                    if (!StreamsRepository.skipAutoPlayStream(selectedStream)) {
                        NuvioToastController.show(error.serverPlaybackMessage())
                    }
                    return@LaunchedEffect
                }
        } else if (DirectDebridPlaybackResolver.shouldResolveToPlayableStream(selectedStream)) {
            StreamsRepository.setOverlayVisible(true, getString(Res.string.debrid_resolving_stream))
            when (
                val resolved = DirectDebridPlaybackResolver.resolveToPlayableStream(
                    stream = selectedStream,
                    season = launch.seasonNumber,
                    episode = launch.episodeNumber,
                )
            ) {
                is DirectDebridPlayableResult.Success -> resolved.stream
                else -> {
                    val hasNextCandidate = StreamsRepository.skipAutoPlayStream(selectedStream)
                    if (!hasNextCandidate) {
                        resolved.toastMessage()?.let { NuvioToastController.show(it) }
                    }
                    if (!hasNextCandidate && resolved == DirectDebridPlayableResult.Stale) {
                        StreamsRepository.reload(
                            type = launch.type,
                            videoId = effectiveVideoId,
                            parentMetaId = launch.parentMetaId,
                            season = launch.seasonNumber,
                            episode = launch.episodeNumber,
                            manualSelection = launch.manualSelection,
                        )
                    }
                    return@LaunchedEffect
                }
            }
        } else {
            selectedStream
        }
        val sourceUrl = stream.playableDirectUrl
        if (sourceUrl == null && stream.needsLocalDebridResolve && stream.p2pInfoHash != null) {
            autoPlayHandled = true
            requestOrOpenP2pStream(
                stream = stream,
                resolvedResumePositionMs = launch.resumePositionMs,
                resolvedResumeProgressFraction = launch.resumeProgressFraction,
                forceExternal = false,
                forceInternal = true,
                isAutoPlay = true,
            )
            StreamsRepository.consumeAutoPlay()
            return@LaunchedEffect
        }
        if (sourceUrl == null) {
            StreamsRepository.skipAutoPlayStream(selectedStream)
            return@LaunchedEffect
        }
        autoPlayHandled = true
        val serverResumeMs = serverResumePositionMs(stream)
        if (playerSettings.streamReuseLastLinkEnabled && stream.serverTarget == null) {
            val cacheKey = StreamLinkCacheRepository.contentKey(
                type = launch.type,
                videoId = effectiveVideoId,
                parentMetaId = launch.parentMetaId,
                season = launch.seasonNumber,
                episode = launch.episodeNumber,
            )
            StreamLinkCacheRepository.save(
                contentKey = cacheKey,
                url = sourceUrl,
                streamName = stream.streamLabel,
                addonName = stream.addonName,
                addonId = stream.addonId,
                requestHeaders = sanitizePlaybackHeaders(stream.behaviorHints.proxyHeaders?.request),
                responseHeaders = sanitizePlaybackResponseHeaders(stream.behaviorHints.proxyHeaders?.response),
                filename = stream.behaviorHints.filename,
                videoSize = stream.behaviorHints.videoSize,
                bingeGroup = stream.behaviorHints.bingeGroup,
                streamType = stream.streamType,
                contentLanguage = resolveLaunchContentLanguage(),
            )
        }
        val playerLaunch = PlayerLaunch(
            profileId = launch.profileId,
            title = launch.title,
            sourceUrl = sourceUrl,
            sourceHeaders = sanitizePlaybackHeaders(stream.behaviorHints.proxyHeaders?.request),
            sourceResponseHeaders = sanitizePlaybackResponseHeaders(stream.behaviorHints.proxyHeaders?.response),
            externalSubtitles = stream.externalSubtitles,
            streamType = stream.streamType,
            logo = launch.logo,
            poster = launch.poster,
            background = launch.background,
            seasonNumber = launch.seasonNumber,
            episodeNumber = launch.episodeNumber,
            episodeTitle = launch.episodeTitle,
            episodeThumbnail = launch.episodeThumbnail,
            streamTitle = stream.streamLabel,
            streamSubtitle = stream.streamSubtitle,
            bingeGroup = stream.behaviorHints.bingeGroup,
            subtitleVideoParams = stream.behaviorHints.toSubtitleVideoParams(),
            pauseDescription = pauseDescription,
            providerName = stream.addonName,
            providerAddonId = stream.addonId,
            contentType = launch.type,
            videoId = effectiveVideoId,
            parentMetaId = launch.parentMetaId ?: effectiveVideoId,
            parentMetaType = launch.parentMetaType ?: launch.type,
            initialPositionMs = serverResumeMs ?: launch.resumePositionMs ?: 0L,
            initialProgressFraction = launch.resumeProgressFraction.takeIf { serverResumeMs == null },
            contentLanguage = resolveLaunchContentLanguage(),
            sourceFilename = stream.behaviorHints.filename,
            stream = stream,
        )
        if (externalPlayerSupported && playerSettings.externalPlayerEnabled && stream.serverTarget == null) {
            openExternalPlayback(playerLaunch)
            StreamsRepository.consumeAutoPlay()
            StreamsRepository.cancelLoading()
            return@LaunchedEffect
        }
        StreamsRepository.consumeAutoPlay()
        StreamsRepository.cancelLoading()
        autoPlayNavigationStarted = true
        val launchId = PlayerLaunchStore.put(playerLaunch)
        navController.navigate(PlayerRoute(launchId = launchId, title = playerLaunch.title)) {
            popUpTo<StreamRoute> { inclusive = true }
        }
    }

    if (!hasResolvedVideoId) {
        if (showLoadingScreen) {
            StreamLoadingScreen(
                launch = launch,
                state = StreamsUiState(),
                showStatus = playerSettings.showPlayerLoadingStatus,
                resolvingDebridStream = false,
                onBack = onBack,
            )
            return
        }
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            NuvioLoadingIndicator()
        }
        return
    }

    fun openSelectedStream(
        stream: StreamItem,
        resolvedResumePositionMs: Long?,
        resolvedResumeProgressFraction: Float?,
        forceExternal: Boolean,
        forceInternal: Boolean,
        saveForReuse: Boolean = true,
    ) {
        if (stream.needsServerPreparation) {
            if (preparingServerStream) return
            streamRouteScope.launch {
                preparingServerStream = true
                val prepared = runCatching { ServerPlayback.prepare(stream) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrElse { error ->
                        preparingServerStream = false
                        NuvioToastController.show(error.serverPlaybackMessage())
                        return@launch
                    }
                val serverResumeMs = serverResumePositionMs(prepared)
                preparingServerStream = false
                openSelectedStream(
                    stream = prepared,
                    resolvedResumePositionMs = serverResumeMs ?: resolvedResumePositionMs,
                    resolvedResumeProgressFraction = resolvedResumeProgressFraction.takeIf { serverResumeMs == null },
                    forceExternal = false,
                    forceInternal = true,
                )
            }
            return
        }
        if (DirectDebridPlaybackResolver.shouldResolveToPlayableStream(stream)) {
            if (resolvingDebridStream) return
            streamRouteScope.launch {
                resolvingDebridStream = true
                val resolved = DirectDebridPlaybackResolver.resolveToPlayableStream(
                    stream = stream,
                    season = launch.seasonNumber,
                    episode = launch.episodeNumber,
                )
                resolvingDebridStream = false
                when (resolved) {
                    is DirectDebridPlayableResult.Success -> openSelectedStream(
                        stream = resolved.stream,
                        resolvedResumePositionMs = resolvedResumePositionMs,
                        resolvedResumeProgressFraction = resolvedResumeProgressFraction,
                        forceExternal = forceExternal,
                        forceInternal = forceInternal,
                    )
                    else -> {
                        resolved.toastMessage()?.let { NuvioToastController.show(it) }
                        if (resolved == DirectDebridPlayableResult.Stale) {
                            StreamsRepository.reload(
                                type = launch.type,
                                videoId = effectiveVideoId,
                                parentMetaId = launch.parentMetaId,
                                season = launch.seasonNumber,
                                episode = launch.episodeNumber,
                                manualSelection = launch.manualSelection,
                            )
                        }
                    }
                }
            }
            return
        }
        if (stream.needsLocalDebridResolve && stream.p2pInfoHash != null) {
            requestOrOpenP2pStream(
                stream = stream,
                resolvedResumePositionMs = resolvedResumePositionMs,
                resolvedResumeProgressFraction = resolvedResumeProgressFraction,
                forceExternal = forceExternal,
                forceInternal = forceInternal,
                isAutoPlay = false,
            )
            return
        }
        if (stream.youTubeIdToResolve != null) {
            if (resolvingYouTubeStream) return
            streamRouteScope.launch {
                resolvingYouTubeStream = true
                val resolved = YouTubeStreamResolver.Default.resolve(stream)
                resolvingYouTubeStream = false
                if (resolved == null) {
                    NuvioToastController.show(getString(Res.string.youtube_resolution_failed))
                    return@launch
                }
                openSelectedStream(
                    stream = resolved,
                    resolvedResumePositionMs = resolvedResumePositionMs,
                    resolvedResumeProgressFraction = resolvedResumeProgressFraction,
                    forceExternal = forceExternal,
                    forceInternal = forceInternal,
                    // The resolved URL expires after a few hours, so it isn't kept for reuse.
                    saveForReuse = false,
                )
            }
            return
        }
        if (stream.shouldOpenExternally) {
            val opened = stream.externalOpenUrl?.let { url -> openExternalStreamUrl(url) } == true
            if (opened) {
                StreamsRepository.cancelLoading()
            }
            return
        }
        val sourceUrl = stream.playableDirectUrl ?: return
        if (saveForReuse && playerSettings.streamReuseLastLinkEnabled && stream.serverTarget == null) {
            val cacheKey = StreamLinkCacheRepository.contentKey(
                type = launch.type,
                videoId = effectiveVideoId,
                parentMetaId = launch.parentMetaId,
                season = launch.seasonNumber,
                episode = launch.episodeNumber,
            )
            StreamLinkCacheRepository.save(
                contentKey = cacheKey,
                url = sourceUrl,
                streamName = stream.streamLabel,
                addonName = stream.addonName,
                addonId = stream.addonId,
                requestHeaders = sanitizePlaybackHeaders(stream.behaviorHints.proxyHeaders?.request),
                responseHeaders = sanitizePlaybackResponseHeaders(stream.behaviorHints.proxyHeaders?.response),
                filename = stream.behaviorHints.filename,
                videoSize = stream.behaviorHints.videoSize,
                bingeGroup = stream.behaviorHints.bingeGroup,
                streamType = stream.streamType,
                contentLanguage = resolveLaunchContentLanguage(),
            )
        }
        val playerLaunch = PlayerLaunch(
            profileId = launch.profileId,
            title = launch.title,
            sourceUrl = sourceUrl,
            sourceHeaders = sanitizePlaybackHeaders(stream.behaviorHints.proxyHeaders?.request),
            sourceResponseHeaders = sanitizePlaybackResponseHeaders(stream.behaviorHints.proxyHeaders?.response),
            externalSubtitles = stream.externalSubtitles,
            streamType = stream.streamType,
            logo = launch.logo,
            poster = launch.poster,
            background = launch.background,
            seasonNumber = launch.seasonNumber,
            episodeNumber = launch.episodeNumber,
            episodeTitle = launch.episodeTitle,
            episodeThumbnail = launch.episodeThumbnail,
            streamTitle = stream.streamLabel,
            streamSubtitle = stream.streamSubtitle,
            bingeGroup = stream.behaviorHints.bingeGroup,
            subtitleVideoParams = stream.behaviorHints.toSubtitleVideoParams(),
            pauseDescription = pauseDescription,
            providerName = stream.addonName,
            providerAddonId = stream.addonId,
            contentType = launch.type,
            videoId = effectiveVideoId,
            parentMetaId = launch.parentMetaId ?: effectiveVideoId,
            parentMetaType = launch.parentMetaType ?: launch.type,
            initialPositionMs = resolvedResumePositionMs ?: 0L,
            initialProgressFraction = resolvedResumeProgressFraction,
            contentLanguage = resolveLaunchContentLanguage(),
            sourceFilename = stream.behaviorHints.filename,
            stream = stream,
        )

        if (!forceInternal && externalPlayerSupported && (forceExternal || playerSettings.externalPlayerEnabled)) {
            streamRouteScope.launch {
                openExternalPlayback(playerLaunch)
                StreamsRepository.cancelLoading()
            }
            return
        }

        val launchId = PlayerLaunchStore.put(playerLaunch)
        StreamsRepository.cancelLoading()
        navController.navigate(
            PlayerRoute(launchId = launchId, title = playerLaunch.title)
        )
    }

    LaunchedEffect(reuseNavigated) {
        if (reuseNavigated) {
            StreamsRepository.setOverlayVisible(false)
        }
    }

    val partyState by PartyRepository.state.collectAsStateWithLifecycle()
    val partyStream by PartyRepository.sharedStream.collectAsStateWithLifecycle()
    val party = partyState.party
    val contentKey = partyMediaKey(
        metaType = launch.parentMetaType ?: launch.type,
        metaId = launch.parentMetaId ?: effectiveVideoId,
        season = launch.seasonNumber,
        episode = launch.episodeNumber,
    )
    val partySource = party?.media?.takeIf { it.key == contentKey }?.source
    val partySourceLabel = stringResource(Res.string.party_source)
    val streamHighlight: (StreamItem) -> String? = remember(partySource, partySourceLabel) {
        { stream -> if (partySource?.matches(stream) == true) partySourceLabel else null }
    }
    val sharedLabel = stringResource(Res.string.party_shared_by, party?.member(party.hostMemberId)?.displayName.orEmpty())
    val isHost = party?.isHost == true
    val sharedStream = remember(partyStream, sharedLabel, isHost, contentKey) {
        partyStream
            ?.takeIf { !isHost && it.mediaKey == contentKey }
            ?.let { SharedStream(label = sharedLabel, stream = it.toStreamItem()) }
    }

    // The stream list judges each stream's compression and name by it; the details screen has usually loaded it.
    var metaLoaded by remember(launch.parentMetaId, effectiveVideoId) { mutableStateOf(false) }
    val meta by produceState<MetaDetails?>(null, launch.parentMetaId, effectiveVideoId) {
        val metaType = launch.parentMetaType ?: launch.type
        val metaId = launch.parentMetaId ?: effectiveVideoId
        value = MetaDetailsRepository.peek(metaType, metaId)
            ?: runCatching { MetaDetailsRepository.fetch(metaType, metaId) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
        metaLoaded = true
    }
    val runtimeMinutes = meta?.runtimeMinutes(launch.seasonNumber, launch.episodeNumber)
    val expectedRelease = remember(meta, launch.title, launch.seasonNumber, launch.episodeNumber) {
        ExpectedRelease(
            title = meta?.name ?: launch.title,
            originalTitle = meta?.originalTitle,
            // A show's year is its first season's; its releases name their own season's year or none. So only a movie's
            // and a first season's releases are told by it: "ONE PIECE 2023 S01E01" (the live-action remake) is listed
            // for the 1999 anime's first episode.
            year = meta?.releaseInfo?.take(4)?.toIntOrNull()
                ?.takeIf { launch.seasonNumber == null || launch.seasonNumber == 1 },
            season = launch.seasonNumber,
            episode = launch.episodeNumber,
        )
    }

    // Once the addons have answered, or a few seconds after the first torrents came, the best links play in turn.
    LaunchedEffect(findingLink, reuseHandled, reuseNavigated, metaLoaded, expectedStreamsRequestToken) {
        if (!findingLink || !reuseHandled || reuseNavigated || !metaLoaded) return@LaunchedEffect
        val listed = StreamsRepository.uiState.first { state ->
            state.requestToken == expectedStreamsRequestToken &&
                (!state.isAnyLoading || state.groups.any { group -> group.streams.any { it.p2pInfoHash != null } })
        }
        if (listed.isAnyLoading) {
            withTimeoutOrNull(FindLinkWaitMs) {
                StreamsRepository.uiState.first { it.requestToken != expectedStreamsRequestToken || !it.isAnyLoading }
            }
        }
        val streams = StreamsRepository.uiState.value.groups.flatMap { it.streams }
        val queue = withContext(Dispatchers.Default) {
            bestLinkQueue(streams, runtimeMinutes, expectedRelease, linkMemory, first = rememberedLink)
        }
        linkQueueLog.i {
            "Links to try: " + queue.joinToString { link ->
                "${link.resolution.label} ${link.infoHash.take(12)} ${link.neededBitsPerSecond.toLong() / 1000} kbit/s"
            }
        }
        val first = queue.firstOrNull()
        if (first == null) {
            findingLink = false
            return@LaunchedEffect
        }
        val resume = resolveStreamResumeState(
            progress = WatchProgressRepository.progressForVideo(
                videoId = effectiveVideoId,
                parentMetaId = launch.parentMetaId,
                seasonNumber = launch.seasonNumber,
                episodeNumber = launch.episodeNumber,
            ),
            initialPositionMs = launch.resumePositionMs,
            initialProgressFraction = launch.resumeProgressFraction,
            startFromBeginning = launch.startFromBeginning,
        )
        openP2pStream(
            stream = first.stream,
            resolvedResumePositionMs = resume.positionMs,
            resolvedResumeProgressFraction = resume.progressFraction,
            replaceStreamRoute = true,
            linkTries = queue,
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        CompositionLocalProvider(
            LocalStreamHighlight provides streamHighlight,
            LocalSharedStream provides sharedStream,
            LocalStreamRuntimeMinutes provides runtimeMinutes,
            LocalExpectedRelease provides expectedRelease,
        ) {
            StreamsScreen(
                showLoadingScreen = showLoadingScreen,
                type = launch.type,
                videoId = effectiveVideoId,
                parentMetaId = launch.parentMetaId ?: effectiveVideoId,
                parentMetaType = launch.parentMetaType ?: launch.type,
                title = launch.title,
                logo = launch.logo,
                poster = launch.poster,
                background = launch.background,
                seasonNumber = launch.seasonNumber,
                episodeNumber = launch.episodeNumber,
                episodeTitle = launch.episodeTitle,
                episodeThumbnail = launch.episodeThumbnail,
                resumePositionMs = launch.resumePositionMs,
                resumeProgressFraction = launch.resumeProgressFraction,
                manualSelection = launch.manualSelection,
                startFromBeginning = launch.startFromBeginning,
                onStreamSelected = { stream, resolvedResumePositionMs, resolvedResumeProgressFraction ->
                    openSelectedStream(
                        stream = stream,
                        resolvedResumePositionMs = resolvedResumePositionMs,
                        resolvedResumeProgressFraction = resolvedResumeProgressFraction,
                        forceExternal = false,
                        forceInternal = false,
                        saveForReuse = stream != sharedStream?.stream,
                    )
                },
                onStreamActionOpen = { stream, openExternally, resolvedResumePositionMs, resolvedResumeProgressFraction ->
                    openSelectedStream(
                        stream = stream,
                        resolvedResumePositionMs = resolvedResumePositionMs,
                        resolvedResumeProgressFraction = resolvedResumeProgressFraction,
                        forceExternal = openExternally,
                        forceInternal = !openExternally,
                    )
                },
                onBack = onBack,
                modifier = Modifier.fillMaxSize(),
            )
        }
        pendingP2pStreamOpen?.let { pending ->
            P2pConsentDialog(
                onEnableP2p = {
                    P2pSettingsRepository.setP2pEnabled(true)
                    pendingP2pStreamOpen = null
                    openP2pStream(
                        stream = pending.stream,
                        resolvedResumePositionMs = pending.resumePositionMs,
                        resolvedResumeProgressFraction = pending.resumeProgressFraction,
                        replaceStreamRoute = pending.isAutoPlay,
                    )
                },
                onDismiss = {
                    if (pending.isAutoPlay) {
                        StreamsRepository.skipAutoPlayStream(pending.stream)
                        StreamsRepository.consumeAutoPlay()
                    }
                    pendingP2pStreamOpen = null
                },
            )
        }
        if (showLoadingScreen) {
            StreamLoadingScreen(
                launch = launch,
                state = streamsUiState.takeIf { it.requestToken == expectedStreamsRequestToken } ?: StreamsUiState(),
                showStatus = playerSettings.showPlayerLoadingStatus,
                resolvingDebridStream = resolvingDebridStream,
                resolvingYouTubeStream = resolvingYouTubeStream,
                onBack = onBack,
                preparingPlayback = preparingServerStream,
            )
        }
    }
}

// How long the link search waits for slower addons once the first torrents are listed.
private const val FindLinkWaitMs = 3_000L

private val linkQueueLog = Logger.withTag("LinkQueue")
