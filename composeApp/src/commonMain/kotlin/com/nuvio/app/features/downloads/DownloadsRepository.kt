package com.nuvio.app.features.downloads

import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.debrid.DirectDebridPlayableResult
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.debrid.toastMessage
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.p2p.P2pSettingsRepository
import com.nuvio.app.features.p2p.buildP2pMagnetUri
import com.nuvio.app.features.player.DeviceLanguagePreferences
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.player.addonSubtitleRequests
import com.nuvio.app.features.player.resolveContentLanguage
import com.nuvio.app.features.player.resolvePreferredSubtitleLanguageTargets
import com.nuvio.app.features.player.toSubtitleVideoParams
import com.nuvio.app.features.streams.StreamItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString

object DownloadsRepository {
    private const val MaxDownloadAttempts = 3

    private val _uiState = MutableStateFlow(DownloadsUiState())
    val uiState: StateFlow<DownloadsUiState> = _uiState.asStateFlow()

    private val _promptedDownloadIds = MutableStateFlow<List<String>>(emptyList())

    /**
     * The downloads the in-app prompt follows, empty when it is hidden: one download, or every download of a batch
     * such as a season. Set when one starts, finishes or fails; a batch comes back once it has finished.
     */
    val promptedDownloadIds: StateFlow<List<String>> = _promptedDownloadIds.asStateFlow()

    // The downloads started together with each download of a batch, in their order; only kept while the app runs.
    private val batchOf = mutableMapOf<String, List<String>>()

    private val activeHandles = mutableMapOf<String, DownloadsTaskHandle>()
    private var hasLoaded = false
    private var nextDownloadOrdinal = 0L

    // One coroutine at a time touches [describing]; the work itself suspends on the network and the disk.
    private val describeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val describing = mutableSetOf<String>()

    // Downloads start here, so resolving their streams goes on after the screen that asked has closed.
    private val startScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun ensureLoaded() {
        if (hasLoaded) return
        loadFromDisk()
    }

    fun onProfileChanged() {
        loadFromDisk()
    }

    fun dismissPrompt() {
        _promptedDownloadIds.value = emptyList()
    }

    fun clearLocalState() {
        activeHandles.values.forEach(DownloadsTaskHandle::cancel)
        activeHandles.clear()
        hasLoaded = false
        _promptedDownloadIds.value = emptyList()
        batchOf.clear()
        _uiState.value = DownloadsUiState()
        notifyLiveStatusPlatform()
    }

    fun findPlayableDownloadByVideoId(videoId: String?): DownloadItem? {
        ensureLoaded()
        val normalizedVideoId = videoId?.trim().orEmpty()
        if (normalizedVideoId.isBlank()) return null
        return _uiState.value.items.firstOrNull { item ->
            item.videoId == normalizedVideoId && item.hasPlayableLocalFile()
        }
    }

    fun findPlayableDownload(
        parentMetaId: String,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        videoId: String? = null,
    ): DownloadItem? {
        ensureLoaded()
        val items = _uiState.value.items
        val normalizedParentMetaId = parentMetaId.trim()

        findPlayableDownloadByVideoId(videoId)?.let { return it }

        return if (seasonNumber != null && episodeNumber != null) {
            items.firstOrNull { item ->
                item.parentMetaId == normalizedParentMetaId &&
                    item.seasonNumber == seasonNumber &&
                    item.episodeNumber == episodeNumber &&
                    item.hasPlayableLocalFile()
            }
        } else {
            items.firstOrNull { item ->
                item.parentMetaId == normalizedParentMetaId &&
                    item.seasonNumber == null &&
                    item.episodeNumber == null &&
                    item.hasPlayableLocalFile()
            }
        }
    }

    /** The saved copy of an artwork URL from any download, so the image shows offline. */
    fun localArtworkUri(url: String): String? {
        ensureLoaded()
        return _uiState.value.items.firstNotNullOfOrNull { it.localArtworkUri(url) }
    }

    fun playableLocalFileUri(item: DownloadItem): String? {
        ensureLoaded()
        if (item.status != DownloadStatus.Completed) return null
        val resolvedUri = DownloadsPlatformDownloader.resolveLocalFileUri(
            localFileUri = item.localFileUri,
            destinationFileName = item.fileName,
        ) ?: return null

        if (resolvedUri != item.localFileUri) {
            mutateItem(item.id) { current ->
                if (current.fileName == item.fileName) {
                    current.copy(
                        localFileUri = resolvedUri,
                        updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                    )
                } else {
                    current
                }
            }
        }

        return resolvedUri
    }

    /** Starts [request]'s download, resolving a debrid stream to its file first; a problem shows as a toast. */
    fun download(request: DownloadRequest) {
        startScope.launch { resolveAndEnqueue(request, batch = null).message?.let(NuvioToastController::show) }
    }

    /**
     * Starts the downloads of several episodes one after the other as one batch the prompt follows, leaving out
     * the episodes downloaded or downloading by now. One toast tells how many could not start.
     */
    fun downloadBatch(requests: List<DownloadRequest>) {
        ensureLoaded()
        val pending = requests.filterNot { request ->
            hasDownload(request.target.parentMetaId, request.target.seasonNumber, request.target.episodeNumber)
        }
        if (pending.size <= 1) {
            pending.forEach(::download)
            return
        }
        startScope.launch {
            val batch = mutableListOf<String>()
            val problems = pending.mapNotNull { request ->
                resolveAndEnqueue(request, batch).takeUnless { it.started }?.message
            }
            if (problems.isNotEmpty()) {
                NuvioToastController.show(
                    getString(Res.string.downloads_batch_not_started, problems.size, pending.size, problems.first()),
                )
            }
        }
    }

    /** Whether the episode, or the movie when both numbers are null, is downloaded or downloading. */
    fun hasDownload(parentMetaId: String, seasonNumber: Int?, episodeNumber: Int?): Boolean {
        ensureLoaded()
        val key = buildLogicalKey(parentMetaId, seasonNumber, episodeNumber)
        return _uiState.value.items.any { it.logicalContentKey == key && it.status != DownloadStatus.Failed }
    }

    /** Whether [stream] can be downloaded here: a supported direct file, a torrent for P2P, or a debrid stream. */
    fun canDownload(stream: StreamItem): Boolean =
        stream.downloadTorrentSource() != null ||
            DirectDebridPlaybackResolver.shouldResolveToPlayableStream(stream) ||
            stream.playableDirectUrl?.isSupportedDownloadUrl() == true

    fun enqueueFromStream(request: DownloadRequest): DownloadEnqueueResult = enqueue(request, batch = null)

    /** Enqueues [request]; with a [batch], the new download joins it and the prompt follows the whole batch. */
    private fun enqueue(request: DownloadRequest, batch: MutableList<String>?): DownloadEnqueueResult {
        ensureLoaded()
        val target = request.target
        val stream = request.stream

        val torrentSource = stream.downloadTorrentSource()
        val sourceUrl = torrentSource?.let { buildP2pMagnetUri(it.infoHash, it.trackers) }
            ?: stream.playableDirectUrl
                ?.trim()
                ?.takeIf { it.isNotBlank() }
            ?: return DownloadEnqueueResult.MissingUrl

        if (torrentSource == null && !sourceUrl.isSupportedDownloadUrl()) {
            return DownloadEnqueueResult.UnsupportedFormat
        }

        val now = DownloadsClock.nowEpochMs()
        val logicalKey = buildLogicalKey(
            parentMetaId = target.parentMetaId,
            seasonNumber = target.seasonNumber,
            episodeNumber = target.episodeNumber,
        )

        var replacedExisting = false
        val currentItems = _uiState.value.items.toMutableList()
        val existing = currentItems.firstOrNull { it.logicalContentKey == logicalKey }
        if (existing != null) {
            replacedExisting = true
            activeHandles.remove(existing.id)?.cancel()
            removeDownloadFiles(existing)
            currentItems.removeAll { it.id == existing.id }
        }

        val downloadId = nextDownloadId(now)
        val fileName = buildFileName(
            title = target.title,
            seasonNumber = target.seasonNumber,
            episodeNumber = target.episodeNumber,
            episodeTitle = target.episodeTitle,
            fallbackTitle = stream.streamLabel,
            sourceUrl = torrentSource?.filename ?: sourceUrl,
            downloadId = downloadId,
        )

        val item = DownloadItem(
            id = downloadId,
            contentType = target.contentType,
            parentMetaId = target.parentMetaId,
            parentMetaType = target.parentMetaType,
            videoId = target.videoId,
            title = target.title,
            logo = target.logo,
            poster = target.poster,
            background = target.background,
            seasonNumber = target.seasonNumber,
            episodeNumber = target.episodeNumber,
            episodeTitle = target.episodeTitle,
            episodeThumbnail = target.episodeThumbnail,
            streamTitle = stream.streamLabel,
            streamSubtitle = stream.streamSubtitle,
            providerName = stream.addonName,
            providerAddonId = stream.addonId,
            sourceUrl = sourceUrl,
            torrentSource = torrentSource,
            sourceHeaders = sanitizeRequestHeaders(stream.behaviorHints.proxyHeaders?.request),
            sourceResponseHeaders = sanitizeResponseHeaders(stream.behaviorHints.proxyHeaders?.response),
            subtitleRequests = addonSubtitleRequests(
                type = target.contentType,
                videoId = target.videoId,
                videoParams = stream.behaviorHints.toSubtitleVideoParams(),
            ),
            sourceSubtitles = stream.externalSubtitles,
            subtitleLanguages = preferredSubtitleLanguages(),
            contentLanguage = MetaDetailsRepository.peek(target.parentMetaType, target.parentMetaId)?.originalLanguage(),
            localFileUri = null,
            fileName = fileName,
            status = DownloadStatus.Downloading,
            downloadedBytes = 0L,
            totalBytes = null,
            errorMessage = null,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
        )

        currentItems.add(0, item)
        publish(currentItems)
        persist()
        startDownload(item)
        if (batch == null) {
            _promptedDownloadIds.value = listOf(item.id)
        } else {
            batch += item.id
            val ids = batch.toList()
            ids.forEach { batchOf[it] = ids }
            _promptedDownloadIds.value = ids
        }

        return if (replacedExisting) {
            DownloadEnqueueResult.Replaced
        } else {
            DownloadEnqueueResult.Started
        }
    }

    fun pauseDownload(downloadId: String) {
        ensureLoaded()
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return
        if (item.status != DownloadStatus.Downloading) return

        activeHandles.remove(downloadId)?.cancel()
        mutateItem(downloadId) { current ->
            current.copy(
                status = DownloadStatus.Paused,
                updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                errorMessage = null,
            )
        }
    }

    fun pauseActiveDownloads() {
        ensureLoaded()
        _uiState.value.items
            .filter { it.status == DownloadStatus.Downloading }
            .map { it.id }
            .forEach(::pauseDownload)
    }

    fun resumeDownload(downloadId: String) {
        ensureLoaded()
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return
        if (item.status != DownloadStatus.Paused && item.status != DownloadStatus.Failed) return

        val reset = item.copy(
            status = DownloadStatus.Downloading,
            errorMessage = null,
            localFileUri = null,
            updatedAtEpochMs = DownloadsClock.nowEpochMs(),
        )

        replaceItem(reset)
        persist()
        startDownload(reset)
    }

    fun retryDownload(downloadId: String) {
        resumeDownload(downloadId)
    }

    internal fun reattachBackgroundDownload(downloadId: String) {
        if (!hasLoaded) return
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return
        activeHandles.remove(downloadId)?.cancel()
        val restored = DownloadsPlatformDownloader.restoreItem(item)
        replaceItem(restored)
        persist()
        if (restored.status == DownloadStatus.Downloading) startDownload(restored)
    }

    fun cancelDownload(downloadId: String) {
        ensureLoaded()
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return

        activeHandles.remove(downloadId)?.cancel()
        removeDownloadFiles(item)

        publish(_uiState.value.items.filterNot { it.id == downloadId })
        persist()
    }

    private fun loadFromDisk() {
        _promptedDownloadIds.value = emptyList()
        batchOf.clear()
        hasLoaded = true
        val payload = DownloadsStorage.loadPayload().orEmpty().trim()
        if (payload.isEmpty()) {
            _uiState.value = DownloadsUiState()
            notifyLiveStatusPlatform()
            return
        }

        var shouldPersistNormalized = false
        val normalized = DownloadsCodec.decodeItems(payload)
            .map { item ->
                val statusNormalized = DownloadsPlatformDownloader.restoreItem(item)

                val localUriNormalized = normalizeCompletedLocalFileUri(statusNormalized)
                if (localUriNormalized != item) {
                    shouldPersistNormalized = true
                }
                localUriNormalized
            }

        _uiState.value = DownloadsUiState(normalized)
        notifyLiveStatusPlatform()
        if (shouldPersistNormalized) {
            persist()
        }
        normalized.filter { it.status == DownloadStatus.Downloading && it.id !in activeHandles }
            .forEach(::startDownload)
        normalized.forEach(::describe)
    }

    /** Resolves a debrid stream to the file of the request's episode, then enqueues it, into [batch] if given. */
    private suspend fun resolveAndEnqueue(request: DownloadRequest, batch: MutableList<String>?): EnqueueOutcome {
        val resolved = DirectDebridPlaybackResolver.resolveToPlayableStream(
            stream = request.stream,
            season = request.target.seasonNumber,
            episode = request.target.episodeNumber,
        )
        if (resolved !is DirectDebridPlayableResult.Success) {
            return EnqueueOutcome(started = false, message = resolved.toastMessage())
        }
        val result = enqueue(request.copy(stream = resolved.stream), batch)
        return EnqueueOutcome(
            started = result == DownloadEnqueueResult.Started || result == DownloadEnqueueResult.Replaced,
            message = result.toastMessage(),
        )
    }

    private fun startDownload(item: DownloadItem, attempt: Int = 1) {
        val task = DownloadTask()
        activeHandles[item.id] = task

        // A paused, deleted or restarted task can still report back once it has stopped: only the current one counts.
        fun ifCurrent(action: () -> Unit) {
            if (activeHandles[item.id] === task) action()
        }

        task.handle = DownloadsPlatformDownloader.start(
            request = DownloadPlatformRequest(item),
            onProgress = { downloadedBytes, totalBytes ->
                ifCurrent {
                    mutateItem(item.id) { current ->
                        current.copy(
                            downloadedBytes = downloadedBytes.coerceAtLeast(0L),
                            totalBytes = totalBytes?.takeIf { it > 0L },
                            updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                            errorMessage = null,
                        )
                    }
                }
            },
            onSuccess = { localFileUri, totalBytes ->
                ifCurrent {
                    activeHandles.remove(item.id)
                    mutateItem(item.id) { current ->
                        current.copy(
                            status = DownloadStatus.Completed,
                            localFileUri = localFileUri,
                            downloadedBytes = if (totalBytes != null && totalBytes > 0L) {
                                totalBytes
                            } else {
                                current.downloadedBytes
                            },
                            totalBytes = totalBytes?.takeIf { it > 0L } ?: current.totalBytes,
                            errorMessage = null,
                            updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                        )
                    }
                    _uiState.value.items.firstOrNull { it.id == item.id }?.let(::describe)
                }
            },
            onFailure = { message ->
                ifCurrent {
                    activeHandles.remove(item.id)
                    val current = _uiState.value.items.firstOrNull { it.id == item.id }
                    if (current != null && attempt < MaxDownloadAttempts) {
                        startDownload(current, attempt + 1)
                        return@ifCurrent
                    }
                    mutateItem(item.id) { current ->
                        current.copy(
                            status = DownloadStatus.Failed,
                            errorMessage = message.ifBlank { runBlocking { getString(Res.string.download_failed) } },
                            updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                        )
                    }
                }
            },
            onPaused = {
                ifCurrent {
                    activeHandles.remove(item.id)
                    mutateItem(item.id) { current ->
                        current.copy(status = DownloadStatus.Paused, errorMessage = null)
                    }
                }
            },
        )
    }

    /**
     * Fills in what a finished download needs offline: copies of its artwork, the title's original language for
     * the audio choice, the subtitles of its audio languages, and the languages of its audio and subtitles, saved
     * and built in. Whatever can't be had now (no network) is tried again the next time the downloads load.
     */
    private fun describe(item: DownloadItem) {
        if (!item.needsDescription()) return
        describeScope.launch {
            if (!describing.add(item.id)) return@launch
            try {
                val current = _uiState.value.items.firstOrNull { it.id == item.id } ?: return@launch
                val localFileUri = current.localFileUri ?: return@launch
                val localArtwork = DownloadArtwork.save(current, localFileUri)
                val contentLanguage = current.contentLanguage
                    ?: MetaDetailsRepository.fetch(current.parentMetaType, current.parentMetaId)?.originalLanguage()
                // Read again while a subtitle language is pending, as its fetch failed (no network, addon down).
                val languages = current.languages?.takeUnless { DownloadSubtitles.hasPending(localFileUri) } ?: run {
                    val fileLanguages = DownloadsPlatformDownloader
                        .readFileStart(localFileUri, MatroskaTracks.HeadBytes)
                        ?.let(MatroskaTracks::read)
                    // The file now tells the languages it speaks (else take the original one): save their subtitles.
                    val audioLanguages = fileLanguages?.audio?.ifEmpty { null } ?: listOfNotNull(contentLanguage)
                    val subtitleLanguages = current.subtitleLanguages.orEmpty() + audioLanguages
                    DownloadSubtitles.prepare(current, localFileUri, subtitleLanguages)
                    // The saved subtitles come first, then the file's own.
                    DownloadSubtitles.savedLanguages(localFileUri) + (fileLanguages ?: DownloadLanguages())
                }
                mutateItem(item.id) { latest ->
                    latest.copy(
                        localArtwork = localArtwork,
                        contentLanguage = contentLanguage,
                        languages = languages,
                    )
                }
                // Deleted while this ran: drop the artwork and subtitles it saved.
                if (_uiState.value.items.none { it.id == item.id }) {
                    DownloadArtwork.remove(localFileUri)
                    DownloadSubtitleStorage(localFileUri).remove()
                }
            } finally {
                describing.remove(item.id)
            }
        }
    }

    private fun removeDownloadFiles(item: DownloadItem) {
        val localFileUri = playableLocalFileUri(item) ?: item.localFileUri
        DownloadsPlatformDownloader.removeFile(localFileUri)
        DownloadsPlatformDownloader.removePartialFile(item, keepTorrentState = item.torrentNeededElsewhere())
        localFileUri?.let(DownloadArtwork::remove)
    }

    /** Whether another unfinished download, such as an episode of the same season pack, still needs its torrent. */
    private fun DownloadItem.torrentNeededElsewhere(): Boolean {
        val infoHash = torrentSource?.infoHash ?: return false
        return _uiState.value.items.any { other ->
            other.id != id &&
                other.status != DownloadStatus.Completed &&
                other.torrentSource?.infoHash.equals(infoHash, ignoreCase = true)
        }
    }

    private fun mutateItem(downloadId: String, transform: (DownloadItem) -> DownloadItem) {
        var changed = false
        val updated = _uiState.value.items.map { item ->
            if (item.id == downloadId) {
                changed = true
                transform(item)
            } else {
                item
            }
        }

        if (changed) {
            publish(updated)
            persist()
        }
    }

    private fun replaceItem(item: DownloadItem) {
        val updated = _uiState.value.items.map { existing ->
            if (existing.id == item.id) item else existing
        }
        publish(updated)
    }

    private fun publish(items: List<DownloadItem>) {
        val previousStatuses = _uiState.value.items.associate { it.id to it.status }
        items.firstOrNull { item ->
            previousStatuses[item.id] == DownloadStatus.Downloading &&
                (item.status == DownloadStatus.Completed || item.status == DownloadStatus.Failed)
        }?.let { ended ->
            val batch = batchOf[ended.id]
            // A batch comes back when one of it fails, or once none of it is downloading any more.
            val batchGoesOn = batch != null && ended.status == DownloadStatus.Completed &&
                items.any { it.id in batch && it.status == DownloadStatus.Downloading }
            if (!batchGoesOn) _promptedDownloadIds.value = batch ?: listOf(ended.id)
        }
        _uiState.value = DownloadsUiState(
            items = items,
        )
        notifyLiveStatusPlatform()
    }

    private fun notifyLiveStatusPlatform() {
        runCatching {
            DownloadsLiveStatusPlatform.onItemsChanged(_uiState.value.items)
        }
    }

    private fun persist() {
        DownloadsStorage.savePayload(
            DownloadsCodec.encodeItems(_uiState.value.items),
        )
    }

    private fun nextDownloadId(nowEpochMs: Long): String {
        nextDownloadOrdinal += 1L
        return buildString {
            append(nowEpochMs.toString(36))
            append('_')
            append(nextDownloadOrdinal.toString(36))
        }
    }

    private fun normalizeCompletedLocalFileUri(item: DownloadItem): DownloadItem {
        if (item.status != DownloadStatus.Completed) return item
        val resolvedUri = DownloadsPlatformDownloader.resolveLocalFileUri(
            localFileUri = item.localFileUri,
            destinationFileName = item.fileName,
        ) ?: return item
        return if (resolvedUri != item.localFileUri) {
            item.copy(localFileUri = resolvedUri)
        } else {
            item
        }
    }

    private fun DownloadItem.needsDescription(): Boolean =
        status == DownloadStatus.Completed &&
            (contentLanguage == null || languages == null ||
                !DownloadArtwork.isSaved(this) ||
                localFileUri?.let(DownloadSubtitles::hasPending) == true)

    private fun DownloadItem.hasPlayableLocalFile(): Boolean =
        status == DownloadStatus.Completed &&
            DownloadsPlatformDownloader.resolveLocalFileUri(
                localFileUri = localFileUri,
                destinationFileName = fileName,
            ) != null
}

/** Whether a download started and what to tell the user about it, if anything. */
private data class EnqueueOutcome(val started: Boolean, val message: String?)

/** One run of a download; its platform handle is set once the run has started. */
private class DownloadTask : DownloadsTaskHandle {
    var handle: DownloadsTaskHandle? = null

    override fun cancel() {
        handle?.cancel()
    }
}

@Serializable
private data class StoredDownloadsPayload(
    val items: List<DownloadItem> = emptyList(),
)

private object DownloadsCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun decodeItems(payload: String): List<DownloadItem> =
        runCatching {
            json.decodeFromString<StoredDownloadsPayload>(payload).items
        }.getOrDefault(emptyList())

    fun encodeItems(items: Collection<DownloadItem>): String =
        json.encodeToString(
            StoredDownloadsPayload(
                items = items.toList(),
            ),
        )
}

private fun MetaDetails.originalLanguage(): String? = resolveContentLanguage(language, country)

/** The subtitle languages of the player settings. */
private fun preferredSubtitleLanguages(): List<String> {
    PlayerSettingsRepository.ensureLoaded()
    val settings = PlayerSettingsRepository.uiState.value
    return resolvePreferredSubtitleLanguageTargets(
        preferredSubtitleLanguage = settings.preferredSubtitleLanguage,
        secondaryPreferredSubtitleLanguage = settings.secondaryPreferredSubtitleLanguage,
        deviceLanguages = DeviceLanguagePreferences.preferredLanguageCodes(),
    )
}

/** A torrent-only stream the platform can download through the torrent engine, if the user enabled P2P. */
private fun StreamItem.downloadTorrentSource(): DownloadTorrentSource? {
    if (!DownloadsPlatformDownloader.supportsTorrentSources || !needsLocalDebridResolve) return null
    P2pSettingsRepository.ensureLoaded()
    if (!P2pSettingsRepository.uiState.value.p2pEnabled) return null
    return DownloadTorrentSource(
        infoHash = p2pInfoHash ?: return null,
        fileIdx = p2pFileIdx,
        filename = behaviorHints.filename,
        trackers = p2pTrackers,
    )
}

private fun sanitizeRequestHeaders(headers: Map<String, String>?): Map<String, String> =
    headers
        .orEmpty()
        .mapNotNull { (key, value) ->
            val normalizedKey = key.trim()
            val normalizedValue = value.trim()
            if (
                normalizedKey.isBlank() ||
                normalizedValue.isBlank() ||
                normalizedKey.equals("Accept-Encoding", ignoreCase = true) ||
                normalizedKey.equals("Range", ignoreCase = true)
            ) {
                null
            } else {
                normalizedKey to normalizedValue
            }
        }
        .toMap()

private fun sanitizeResponseHeaders(headers: Map<String, String>?): Map<String, String> =
    headers
        .orEmpty()
        .mapNotNull { (key, value) ->
            val normalizedKey = key.trim()
            val normalizedValue = value.trim()
            if (normalizedKey.isBlank() || normalizedValue.isBlank()) {
                null
            } else {
                normalizedKey to normalizedValue
            }
        }
        .toMap()

private fun buildLogicalKey(
    parentMetaId: String,
    seasonNumber: Int?,
    episodeNumber: Int?,
): String = if (seasonNumber != null && episodeNumber != null) {
    "${parentMetaId.trim()}|$seasonNumber|$episodeNumber"
} else {
    "${parentMetaId.trim()}|movie"
}

private fun buildFileName(
    title: String,
    seasonNumber: Int?,
    episodeNumber: Int?,
    episodeTitle: String?,
    fallbackTitle: String,
    sourceUrl: String,
    downloadId: String,
): String {
    val baseTitle = if (seasonNumber != null && episodeNumber != null) {
        buildString {
            append(title)
            append(" S")
            append(seasonNumber.toString().padStart(2, '0'))
            append('E')
            append(episodeNumber.toString().padStart(2, '0'))
            if (!episodeTitle.isNullOrBlank()) {
                append(' ')
                append(episodeTitle)
            }
        }
    } else {
        title.ifBlank { fallbackTitle }
    }

    val extension = sourceUrl.fileExtensionFromUrl()
    return buildString {
        append(baseTitle.sanitizeFileName().ifBlank { "download" }.take(92))
        append('_')
        append(downloadId)
        append('.')
        append(extension)
    }
}

private fun String.sanitizeFileName(): String =
    trim().replace(Regex("[^A-Za-z0-9._ -]"), "_")

private fun String.fileExtensionFromUrl(): String {
    val withoutQuery = substringBefore('?').substringBefore('#')
    val suffix = withoutQuery.substringAfterLast('.', missingDelimiterValue = "")
        .lowercase()
        .trim()

    return if (suffix.length in 2..5 && suffix.all { it.isLetterOrDigit() }) {
        suffix
    } else {
        "mp4"
    }
}

private fun String.isSupportedDownloadUrl(): Boolean {
    val normalized = trim().lowercase()
    if (normalized.startsWith("magnet:")) return false
    if (normalized.endsWith(".m3u8") || normalized.contains(".m3u8?")) return false
    if (normalized.endsWith(".mpd") || normalized.contains(".mpd?")) return false
    if (normalized.endsWith(".torrent") || normalized.contains(".torrent?")) return false
    return normalized.startsWith("http://") || normalized.startsWith("https://")
}
