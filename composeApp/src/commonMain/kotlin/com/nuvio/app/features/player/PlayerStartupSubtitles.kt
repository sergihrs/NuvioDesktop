package com.nuvio.app.features.player

import com.nuvio.app.features.streams.StreamSubtitle
import com.nuvio.app.isDesktop

internal fun String.isLocalSubtitleUri(): Boolean {
    val trimmed = trim()
    val scheme = trimmed.substringBefore(':', missingDelimiterValue = "")
        .lowercase()
    return when {
        scheme == "file" || scheme == "content" || scheme == "android.resource" -> true
        ':' !in trimmed && trimmed.startsWith("/") -> true
        else -> false
    }
}

internal fun StreamSubtitle.toAddonSubtitle(): AddonSubtitle = AddonSubtitle(
    id = url,
    url = url,
    language = language,
    display = name?.takeIf { it.isNotBlank() } ?: language,
    addonName = name,
)

internal fun mergeStreamAndAddonSubtitles(
    addonSubtitles: List<AddonSubtitle>,
    streamSubtitles: List<StreamSubtitle>,
    // Android and iOS load local files (a download's saved subtitles) as player tracks; the desktop player
    // only shows them through the addon subtitle list.
    includeLocalFiles: Boolean = isDesktop,
): List<AddonSubtitle> {
    val listedStreamSubtitles = if (includeLocalFiles) {
        streamSubtitles
    } else {
        streamSubtitles.filterNot { it.url.isLocalSubtitleUri() }
    }
    if (listedStreamSubtitles.isEmpty()) return addonSubtitles
    return (listedStreamSubtitles.map { it.toAddonSubtitle() } + addonSubtitles)
        .distinctBy { "${it.id}|${it.url}" }
}
