package com.nuvio.app.features.player

import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.AddonResource
import com.nuvio.app.features.addons.buildAddonResourceUrl
import com.nuvio.app.features.addons.enabledAddons
import com.nuvio.app.features.addons.fetchAddonResponseText
import com.nuvio.app.features.servers.ServerItemRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.player_addon_subtitle_display_format
import org.jetbrains.compose.resources.getString

@Serializable
data class SubtitleAddonRequest(
    val url: String,
    val addonId: String,
    val addonName: String,
    /** The playing file's name, sent to the addon; a hash match counts only for a subtitle of the same release. */
    val videoFileName: String? = null,
)

internal fun addonSubtitleRequests(
    type: String,
    videoId: String,
    videoParams: SubtitleVideoParams? = null,
): List<SubtitleAddonRequest> {
    if (ServerItemRef.isServerId(videoId)) return emptyList()
    val requestType = canonicalSubtitleType(type)
    val extraPathSegment = buildSubtitleExtraPathSegment(videoParams)
    val videoFileName = videoParams?.normalized()?.filename
    return AddonRepository.uiState.value.addons.enabledAddons().mapNotNull { addon ->
        val manifest = addon.manifest ?: return@mapNotNull null
        if (manifest.resources.none { resource ->
                (resource.name.equals("subtitles", true) || resource.name.equals("subtitle", true)) &&
                    resource.supportsSubtitleType(requestType, videoId)
            }) return@mapNotNull null
        SubtitleAddonRequest(
            url = buildAddonResourceUrl(
                manifestUrl = manifest.transportUrl,
                resource = "subtitles",
                type = requestType,
                id = videoId,
                extraPathSegment = extraPathSegment,
            ),
            addonId = manifest.id,
            addonName = addon.displayTitle,
            videoFileName = videoFileName,
        )
    }
}

internal suspend fun loadAddonSubtitles(
    requests: List<SubtitleAddonRequest>,
    onFailed: (SubtitleAddonRequest) -> Unit = {},
    onLoaded: (SubtitleAddonRequest, List<AddonSubtitle>) -> Unit = { _, _ -> },
): List<AddonSubtitle> = supervisorScope {
    requests.map { request ->
        async {
            val subtitles = try {
                withTimeoutOrNull(10_000L) {
                    parseAddonSubtitles(fetchAddonResponseText(request.url), request)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                null
            }
            currentCoroutineContext().ensureActive()
            if (subtitles == null) onFailed(request)
            onLoaded(request, subtitles.orEmpty())
            subtitles.orEmpty()
        }
    }.awaitAll().flatten()
}

private suspend fun parseAddonSubtitles(response: String, request: SubtitleAddonRequest): List<AddonSubtitle> {
    val subtitles = Json.parseToJsonElement(response).jsonObject["subtitles"]?.jsonArray.orEmpty()
    return subtitles.mapIndexedNotNull { index, element ->
        val obj = element as? JsonObject ?: return@mapIndexedNotNull null
        val url = obj.stringValue("url") ?: return@mapIndexedNotNull null
        val language = listOf("lang", "language", "languageCode", "locale", "label")
            .firstNotNullOfOrNull(obj::stringValue) ?: "unknown"
        AddonSubtitle(
            id = obj.stringValue("id") ?: "${request.addonId}_$index",
            url = url,
            language = normalizeLanguageCode(language) ?: language,
            display = getString(
                Res.string.player_addon_subtitle_display_format,
                getLanguageLabelForCode(language),
                request.addonName,
            ),
            addonName = request.addonName,
            isVideoHashMatch = (obj[SubtitleMatchedByField] as? JsonPrimitive)?.contentOrNull ==
                SubtitleMatchedByVideoHash &&
                isSubtitleForRelease(
                    releaseName = obj.stringValue(SubtitleReleaseNameField),
                    subtitleFileName = obj.stringValue(SubtitleFileNameField),
                    videoFileName = request.videoFileName,
                ),
            fileName = obj.stringValue(SubtitleFileNameField),
        )
    }
}

/**
 * The OpenSubtitles v3 addon tags every result with how it was matched (`"m": "i"` for the IMDb id,
 * `"m": "h"` for the `videoHash` extra) and lists hash matches first. Its hash table links one file to
 * subtitles of many releases (35 subtitles of 20 releases for one 1080p movie file), timed differently,
 * so only a hash match made for the same release as the file is taken as timed for it.
 */
private const val SubtitleMatchedByField = "m"
private const val SubtitleMatchedByVideoHash = "h"

/** OpenSubtitles v3 also gives the subtitle's file name, e.g. "Show.S02E06.720p.WEB-DL_forced.srt". */
private const val SubtitleFileNameField = "subtitleFileName"

/** And the release the subtitle was made for, e.g. "Movie.1995.1080p.BluRay.x264-GROUP". */
private const val SubtitleReleaseNameField = "movieReleaseName"

private val FileExtensionPattern = Regex("\\.(srt|ass|ssa|vtt|sub|mkv|mp4|avi|m4v|webm)$", RegexOption.IGNORE_CASE)
private val NonAlphanumericPattern = Regex("[^a-z0-9]")

/**
 * Whether a subtitle was made for the release of [videoFileName]: its release name, or its file name (which may
 * add a language or track, "Movie.1995.1080p.BluRay.x264-GROUP_track3_eng.srt"), names the same release.
 */
internal fun isSubtitleForRelease(releaseName: String?, subtitleFileName: String?, videoFileName: String?): Boolean {
    val release = videoFileName?.releaseKey()?.takeIf { it.isNotEmpty() } ?: return false
    return releaseName?.releaseKey() == release || subtitleFileName?.releaseKey()?.startsWith(release) == true
}

private fun String.releaseKey(): String =
    substringAfterLast('/').replace(FileExtensionPattern, "").lowercase().replace(NonAlphanumericPattern, "")

private fun canonicalSubtitleType(type: String): String =
    if (type.equals("tv", ignoreCase = true)) "series" else type.lowercase()

private fun AddonResource.supportsSubtitleType(type: String, videoId: String): Boolean {
    val canonical = canonicalSubtitleType(type)
    val typeMatches = types.isEmpty() || types.any { canonicalSubtitleType(it).equals(canonical, ignoreCase = true) }
    return typeMatches && (idPrefixes.isEmpty() || idPrefixes.any { videoId.startsWith(it) })
}

private fun JsonObject.stringValue(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
