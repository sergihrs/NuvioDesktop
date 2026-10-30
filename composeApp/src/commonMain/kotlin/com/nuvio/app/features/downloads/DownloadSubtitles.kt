package com.nuvio.app.features.downloads

import com.nuvio.app.features.addons.httpGetTextWithHeaders
import com.nuvio.app.features.player.PlayerSubtitleCueParser
import com.nuvio.app.features.player.SubtitleAddonRequest
import com.nuvio.app.features.player.addonSubtitleIsForced
import com.nuvio.app.features.player.isForcedSubtitleFileName
import com.nuvio.app.features.player.loadAddonSubtitles
import com.nuvio.app.features.player.normalizeLanguageCode
import com.nuvio.app.features.player.toAddonSubtitle
import com.nuvio.app.features.streams.StreamSubtitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal object DownloadSubtitles {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun prepare(item: DownloadItem, localVideoUri: String): Unit = withContext(Dispatchers.Default) {
        val storage = DownloadSubtitleStorage(localVideoUri)
        val manifest = readManifest(storage)
        val saved = manifest.tracks.filter { storage.localFileUri(it.fileName) != null }.toMutableList()
        if (manifest.complete && saved.size == manifest.tracks.size) return@withContext
        var nextFileIndex = (saved.maxOfOrNull { it.fileName.substringBefore('.').toIntOrNull() ?: -1 } ?: -1) + 1
        val languages = item.subtitleLanguages
        // Forced subtitles are part of the film (foreign-language lines, signs), so they are saved in every language.
        val pending = available(item.subtitleRequests, item.sourceSubtitles)
            .filter { (subtitle, isForced) ->
                (isForced || languages == null || normalizeLanguageCode(subtitle.language) in languages) &&
                    saved.none { it.sourceUrl == subtitle.url }
            }
        for (batch in pending.chunked(4)) {
            val fetched = coroutineScope {
                batch.map { savable ->
                    async {
                        val subtitle = savable.subtitle
                        val body = try {
                            withTimeoutOrNull(15_000L) {
                                httpGetTextWithHeaders(subtitle.url, subtitle.headers.orEmpty())
                            }?.takeIf { it.isNotBlank() && PlayerSubtitleCueParser.parse(it, subtitle.url).isNotEmpty() }
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            null
                        }
                        savable to body
                    }
                }.awaitAll()
            }
            for ((savable, body) in fetched) {
                currentCoroutineContext().ensureActive()
                if (body == null) continue
                val (subtitle, isForced) = savable
                val extension = PlayerSubtitleCueParser.fileExtension(body, subtitle.url)
                // "3.forced.srt": the name tells the player and the downloads list it is forced.
                val fileName = "${nextFileIndex++}${if (isForced) ".forced" else ""}.$extension"
                try {
                    storage.write(fileName, body)
                    saved += DownloadedSubtitle(subtitle.url, fileName, subtitle.language, subtitle.name)
                    storage.write("manifest.json", json.encodeToString(SubtitleManifest(tracks = saved.toList())))
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                }
            }
        }
        currentCoroutineContext().ensureActive()
        runCatching {
            storage.write("manifest.json", json.encodeToString(SubtitleManifest(complete = true, tracks = saved)))
        }
        Unit
    }

    /** The remote subtitles a download of this stream can save, from its addons and the stream itself. */
    suspend fun available(
        requests: List<SubtitleAddonRequest>,
        sourceSubtitles: List<StreamSubtitle>,
    ): List<SavableSubtitle> {
        val addonSubtitles = loadAddonSubtitles(requests).map {
            val subtitle = StreamSubtitle(url = it.url, language = it.language, name = it.display)
            SavableSubtitle(subtitle, addonSubtitleIsForced(it))
        }
        val streamSubtitles = sourceSubtitles.map { SavableSubtitle(it, addonSubtitleIsForced(it.toAddonSubtitle())) }
        return (streamSubtitles + addonSubtitles)
            .distinctBy { it.subtitle.url }
            .filter { it.subtitle.url.startsWith("https://", true) || it.subtitle.url.startsWith("http://", true) }
    }

    fun localSubtitles(localVideoUri: String): List<StreamSubtitle> =
        savedSubtitles(localVideoUri).map { (track, uri) ->
            StreamSubtitle(url = uri, language = track.language, name = track.name)
        }

    /** The languages of the subtitles saved next to the video, forced ones apart. */
    fun savedLanguages(localVideoUri: String): DownloadLanguages {
        val (forced, full) = savedSubtitles(localVideoUri)
            .map { (track, _) -> track }
            .partition { isForcedSubtitleFileName(it.fileName) }
        return DownloadLanguages(subtitles = full.languages(), forcedSubtitles = forced.languages())
    }

    /** The saved subtitles whose files are still there, with their local URIs. */
    private fun savedSubtitles(localVideoUri: String): List<Pair<DownloadedSubtitle, String>> {
        if (!localVideoUri.startsWith("file:")) return emptyList()
        val storage = DownloadSubtitleStorage(localVideoUri)
        return readManifest(storage).tracks.mapNotNull { track ->
            storage.localFileUri(track.fileName)?.let { uri -> track to uri }
        }
    }

    private fun List<DownloadedSubtitle>.languages(): List<String> =
        mapNotNull { normalizeLanguageCode(it.language) }.distinct()

    private fun readManifest(storage: DownloadSubtitleStorage): SubtitleManifest =
        runCatching {
            storage.read("manifest.json")?.let { json.decodeFromString<SubtitleManifest>(it) }
        }.getOrNull() ?: SubtitleManifest()
}

/** A remote subtitle a download can save; a forced one only covers foreign-language lines and signs. */
internal data class SavableSubtitle(val subtitle: StreamSubtitle, val isForced: Boolean)

@Serializable
private data class SubtitleManifest(
    val complete: Boolean = false,
    val tracks: List<DownloadedSubtitle> = emptyList(),
)

@Serializable
private data class DownloadedSubtitle(
    val sourceUrl: String,
    val fileName: String,
    val language: String,
    val name: String? = null,
)

internal expect class DownloadSubtitleStorage(localVideoUri: String) {
    fun read(fileName: String): String?
    fun write(fileName: String, text: String)
    fun localFileUri(fileName: String): String?
    fun remove()
}
