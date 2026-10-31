package com.nuvio.app.features.downloads

import com.nuvio.app.features.addons.httpGetTextWithHeaders
import com.nuvio.app.features.player.PlayerSubtitleCueParser
import com.nuvio.app.features.player.SubtitleAddonRequest
import com.nuvio.app.features.player.SubtitleLanguageMatching
import com.nuvio.app.features.player.addonSubtitleIsForced
import com.nuvio.app.features.player.isForcedSubtitleFileName
import com.nuvio.app.features.player.loadAddonSubtitles
import com.nuvio.app.features.player.normalizeLanguageCode
import com.nuvio.app.features.player.preferringVideoHashMatches
import com.nuvio.app.features.player.toAddonSubtitle
import com.nuvio.app.features.streams.StreamSubtitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal object DownloadSubtitles {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Saves next to the video the subtitles of [languages] it has not saved yet: per language the best
     * [FullSubtitlesPerLanguage] full ones and [ForcedSubtitlesPerLanguage] forced one, so the player's list stays
     * short.
     */
    suspend fun prepare(
        item: DownloadItem,
        localVideoUri: String,
        languages: List<String> = item.subtitleLanguages.orEmpty(),
    ): Unit = withContext(Dispatchers.Default) {
        val storage = DownloadSubtitleStorage(localVideoUri)
        val manifest = readManifest(storage)
        val saved = manifest.tracks.filter { storage.localFileUri(it.fileName) != null }.toMutableList()
        // The languages saved before need nothing more, unless one of their files is gone.
        val done = manifest.languages.takeIf { saved.size == manifest.tracks.size }.orEmpty()
        val missing = languages.distinct() - done.toSet()
        if (missing.isEmpty()) return@withContext
        val choices = subtitlesToSave(
            available = available(item.subtitleRequests, item.sourceSubtitles),
            languages = missing,
            saved = saved.map {
                SavableSubtitle(StreamSubtitle(it.sourceUrl, it.language), isForcedSubtitleFileName(it.fileName))
            },
        )
        val permits = Semaphore(4)
        val fetched = coroutineScope {
            choices.map { choice -> async { choice.fetch(permits) } }.awaitAll().flatten()
        }
        var nextFileIndex = (saved.maxOfOrNull { it.fileName.substringBefore('.').toIntOrNull() ?: -1 } ?: -1) + 1
        for ((savable, body) in fetched) {
            currentCoroutineContext().ensureActive()
            val (subtitle, isForced) = savable
            val extension = PlayerSubtitleCueParser.fileExtension(body, subtitle.url)
            // "3.forced.srt": the name tells the player and the downloads list it is forced.
            val fileName = "${nextFileIndex++}${if (isForced) ".forced" else ""}.$extension"
            try {
                storage.write(fileName, body)
                saved += DownloadedSubtitle(subtitle.url, fileName, subtitle.language, subtitle.name)
                storage.write("manifest.json", json.encodeToString(SubtitleManifest(done, saved.toList())))
            } catch (error: Exception) {
                if (error is CancellationException) throw error
            }
        }
        currentCoroutineContext().ensureActive()
        runCatching {
            storage.write("manifest.json", json.encodeToString(SubtitleManifest(done + missing, saved)))
        }
        Unit
    }

    /**
     * The remote subtitles a download of this stream can save, from the stream itself and its addons, best first:
     * the stream's own, then those an addon matched by the file's hash.
     */
    private suspend fun available(
        requests: List<SubtitleAddonRequest>,
        sourceSubtitles: List<StreamSubtitle>,
    ): List<SavableSubtitle> {
        val addonSubtitles = loadAddonSubtitles(requests).preferringVideoHashMatches().map {
            val subtitle = StreamSubtitle(url = it.url, language = it.language, name = it.display)
            SavableSubtitle(subtitle, addonSubtitleIsForced(it))
        }
        val streamSubtitles = sourceSubtitles.map { SavableSubtitle(it, addonSubtitleIsForced(it.toAddonSubtitle())) }
        return (streamSubtitles + addonSubtitles)
            .distinctBy { it.subtitle.url }
            .filter { it.subtitle.url.startsWith("https://", true) || it.subtitle.url.startsWith("http://", true) }
    }

    /** The first [SubtitleChoice.count] candidates that load, as subtitle and text. */
    private suspend fun SubtitleChoice.fetch(permits: Semaphore): List<Pair<SavableSubtitle, String>> {
        val fetched = mutableListOf<Pair<SavableSubtitle, String>>()
        for (candidate in candidates) {
            if (fetched.size == count) break
            val subtitle = candidate.subtitle
            val body = try {
                permits.withPermit {
                    withTimeoutOrNull(15_000L) { httpGetTextWithHeaders(subtitle.url, subtitle.headers.orEmpty()) }
                }?.takeIf { it.isNotBlank() && PlayerSubtitleCueParser.parse(it, subtitle.url).isNotEmpty() }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                null
            }
            if (body != null) fetched += candidate to body
        }
        return fetched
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

/** Subtitles of one language, full or forced, to save: the first [count] of [candidates] that load. */
internal data class SubtitleChoice(val count: Int, val candidates: List<SavableSubtitle>)

// The best full subtitle and a spare for when it is off, and the forced one.
internal const val FullSubtitlesPerLanguage = 2
internal const val ForcedSubtitlesPerLanguage = 1

/**
 * What to save of [available] (best first) for each of [languages]: up to [FullSubtitlesPerLanguage] full and
 * [ForcedSubtitlesPerLanguage] forced subtitles, counting those [saved] before.
 */
internal fun subtitlesToSave(
    available: List<SavableSubtitle>,
    languages: List<String>,
    saved: List<SavableSubtitle>,
): List<SubtitleChoice> {
    val claimed = saved.mapTo(mutableSetOf()) { it.subtitle.url }
    return languages.flatMap { language ->
        listOf(false to FullSubtitlesPerLanguage, true to ForcedSubtitlesPerLanguage).mapNotNull { (forced, limit) ->
            fun SavableSubtitle.fits() =
                isForced == forced && SubtitleLanguageMatching.matchesLanguageCode(subtitle.language, language)
            val count = limit - saved.count { it.fits() }
            if (count <= 0) return@mapNotNull null
            val candidates = available.filter { it.fits() && claimed.add(it.subtitle.url) }
            SubtitleChoice(count, candidates).takeIf { candidates.isNotEmpty() }
        }
    }
}

@Serializable
private data class SubtitleManifest(
    // The languages whose subtitles were fetched.
    val languages: List<String> = emptyList(),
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
