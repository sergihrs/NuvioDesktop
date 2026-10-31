package com.nuvio.app.features.downloads

import com.nuvio.app.features.player.SubtitleAddonRequest
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamSubtitle
import kotlinx.serialization.Serializable
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_enqueue_missing_url
import nuvio.composeapp.generated.resources.downloads_enqueue_replaced
import nuvio.composeapp.generated.resources.downloads_enqueue_unsupported_format
import org.jetbrains.compose.resources.getString

@Serializable
enum class DownloadStatus {
    Downloading,
    Paused,
    Completed,
    Failed,
}

@Serializable
data class DownloadItem(
    val id: String,
    val contentType: String,
    val parentMetaId: String,
    val parentMetaType: String,
    val videoId: String,
    val title: String,
    val logo: String? = null,
    val poster: String? = null,
    val background: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val episodeTitle: String? = null,
    val episodeThumbnail: String? = null,
    val streamTitle: String,
    val streamSubtitle: String? = null,
    val providerName: String,
    val providerAddonId: String? = null,
    val sourceUrl: String,
    val torrentSource: DownloadTorrentSource? = null,
    val sourceHeaders: Map<String, String> = emptyMap(),
    val sourceResponseHeaders: Map<String, String> = emptyMap(),
    val subtitleRequests: List<SubtitleAddonRequest> = emptyList(),
    val sourceSubtitles: List<StreamSubtitle> = emptyList(),
    // Normalized codes of the user's subtitle languages, saved as the download starts; the subtitles of its audio
    // languages follow once it has finished. Null in older downloads.
    val subtitleLanguages: List<String>? = null,
    // The title's original language, so offline playback can still pick the original audio.
    val contentLanguage: String? = null,
    // The languages it plays with offline; null until the finished download was read.
    val languages: DownloadLanguages? = null,
    // File names of the artwork copies kept with the file, by remote URL.
    val localArtwork: Map<String, String> = emptyMap(),
    val localFileUri: String? = null,
    val fileName: String,
    val status: DownloadStatus,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long? = null,
    val errorMessage: String? = null,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
) {
    val isEpisode: Boolean
        get() = seasonNumber != null && episodeNumber != null

    val isPlayable: Boolean
        get() = status == DownloadStatus.Completed && !localFileUri.isNullOrBlank()

    val displaySubtitle: String
        get() = episodeTitle.orEmpty()

    val progressFraction: Float
        get() {
            val total = totalBytes?.takeIf { it > 0L } ?: return 0f
            return (downloadedBytes.toDouble() / total.toDouble())
                .toFloat()
                .coerceIn(0f, 1f)
        }

    val logicalContentKey: String
        get() = if (isEpisode) {
            "${parentMetaId.trim()}|${seasonNumber ?: -1}|${episodeNumber ?: -1}"
        } else {
            "${parentMetaId.trim()}|movie"
        }

    /** The episode still, else the title's backdrop or poster; null means a placeholder. */
    val rowImageUrl: String?
        get() = listOf(episodeThumbnail, background, poster).firstOrNull { !it.isNullOrBlank() }

    /** The local copy of one of the item's artwork URLs, if it has one. */
    fun localArtworkUri(url: String): String? {
        val fileName = localArtwork[url] ?: return null
        return localFileUri?.let { DownloadArtwork.fileUri(it, fileName) }
    }
}

/** The languages a download plays with offline, normalized and without repeats. */
@Serializable
data class DownloadLanguages(
    val audio: List<String> = emptyList(),
    // Full subtitles, built into the file or saved next to it.
    val subtitles: List<String> = emptyList(),
    // Forced and signs subtitles: they only cover foreign-language lines and on-screen text.
    val forcedSubtitles: List<String> = emptyList(),
) {
    operator fun plus(other: DownloadLanguages): DownloadLanguages = DownloadLanguages(
        audio = (audio + other.audio).distinct(),
        subtitles = (subtitles + other.subtitles).distinct(),
        forcedSubtitles = (forcedSubtitles + other.forcedSubtitles).distinct(),
    )
}

/** Where a torrent download's file comes from; its [DownloadItem.sourceUrl] is then a magnet link. */
@Serializable
data class DownloadTorrentSource(
    val infoHash: String,
    val fileIdx: Int? = null,
    val filename: String? = null,
    val trackers: List<String> = emptyList(),
)

/** The movie or episode a download saves, with what the Downloads tab shows of it. */
data class DownloadTarget(
    val contentType: String,
    val videoId: String,
    val parentMetaId: String,
    val parentMetaType: String,
    val title: String,
    val logo: String?,
    val poster: String?,
    val background: String?,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val episodeTitle: String? = null,
    val episodeThumbnail: String? = null,
)

/** A download to start: what it saves and the stream it saves it from. */
data class DownloadRequest(
    val target: DownloadTarget,
    val stream: StreamItem,
)

data class DownloadsUiState(
    val items: List<DownloadItem> = emptyList(),
) {
    val activeItems: List<DownloadItem>
        get() = items.filter { it.status != DownloadStatus.Completed }

    val completedItems: List<DownloadItem>
        get() = items.filter { it.status == DownloadStatus.Completed }
}

/** The downloads of one movie or show, shown as one poster card in the Library. */
internal data class DownloadGroup(
    val parentMetaId: String,
    val title: String,
    val poster: String?,
    val items: List<DownloadItem>,
) {
    val isShow: Boolean
        get() = items.any(DownloadItem::isEpisode)

    val isDownloading: Boolean
        get() = items.any { it.status == DownloadStatus.Downloading }
}

internal fun List<DownloadItem>.groupedByTitle(): List<DownloadGroup> =
    groupBy { it.parentMetaId }
        .map { (parentMetaId, items) ->
            DownloadGroup(
                parentMetaId = parentMetaId,
                title = items.first().title,
                poster = items.firstNotNullOfOrNull { item ->
                    listOf(item.poster, item.background).firstOrNull { !it.isNullOrBlank() }
                },
                items = items.sortedForSeriesDownloads(),
            )
        }
        .sortedWith(compareBy<DownloadGroup> { it.title.trim().lowercase() }.thenBy { it.parentMetaId })

/** Movies first, then one section per season with specials (season 0) ahead of the rest. */
internal fun List<DownloadItem>.groupedBySeason(): List<Pair<Int?, List<DownloadItem>>> =
    groupBy { item -> item.seasonNumber.takeIf { item.isEpisode } }
        .toList()
        .sortedBy { (season, _) -> season ?: -1 }
        .map { (season, items) -> season to items.sortedForSeriesDownloads() }

enum class DownloadEnqueueResult {
    Started,
    Replaced,
    MissingUrl,
    UnsupportedFormat;

    /** Null when the download prompt alone reports the result. */
    fun toastMessage(): String? = runBlocking {
        when (this@DownloadEnqueueResult) {
            Started -> null
            Replaced -> getString(Res.string.downloads_enqueue_replaced)
            MissingUrl -> getString(Res.string.downloads_enqueue_missing_url)
            UnsupportedFormat -> getString(Res.string.downloads_enqueue_unsupported_format)
        }
    }
}

internal fun List<DownloadItem>.sortedForSeriesDownloads(): List<DownloadItem> =
    sortedWith(downloadSeriesEpisodeComparator)

internal val downloadSeriesEpisodeComparator: Comparator<DownloadItem> =
    compareBy<DownloadItem> { it.seasonNumber ?: Int.MAX_VALUE }
        .thenBy { it.episodeNumber ?: Int.MAX_VALUE }
        .thenBy { it.episodeTitle?.trim().orEmpty().lowercase() }
        .thenBy { it.title.trim().lowercase() }
        .thenBy { it.id }
