package com.nuvio.app.features.streams

import co.touchlab.kermit.Logger
import com.nuvio.app.features.addons.AddonManifest
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.ManagedAddon
import com.nuvio.app.features.addons.buildAddonResourceUrl
import com.nuvio.app.features.addons.enabledAddons
import com.nuvio.app.features.addons.fetchAddonResponseText
import com.nuvio.app.features.debrid.DebridSettings
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.debrid.DebridStreamPresentation
import com.nuvio.app.features.plugins.PluginRepositoryItem
import com.nuvio.app.features.plugins.PluginRuntimeResult
import com.nuvio.app.features.plugins.PluginScraper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.streams_plugin_repository_fallback
import org.jetbrains.compose.resources.getString

internal data class InstalledStreamAddonTarget(
    val addonName: String,
    val addonId: String,
    val manifest: AddonManifest,
)

internal fun ManagedAddon.streamAddonInstanceId(manifestId: String): String =
    "addon:$manifestId:$manifestUrl"

private val streamFetchLog = Logger.withTag("StreamFetch")

/** The addons among these that serve streams for [type] [videoId], in the same order. */
internal fun List<ManagedAddon>.streamAddonTargets(type: String, videoId: String): List<InstalledStreamAddonTarget> =
    mapNotNull { addon ->
        val manifest = addon.manifest ?: return@mapNotNull null
        if (!manifest.supportsStream(type, videoId)) return@mapNotNull null

        InstalledStreamAddonTarget(
            addonName = addon.displayTitle.ifBlank { manifest.name },
            addonId = addon.streamAddonInstanceId(manifest.id),
            manifest = manifest,
        )
    }

/** This addon's streams for [type] [videoId]; a failed fetch comes back as the group's error. */
internal suspend fun InstalledStreamAddonTarget.fetchStreamGroup(
    type: String,
    videoId: String,
    forceRefresh: Boolean = false,
): AddonStreamGroup {
    val url = buildAddonResourceUrl(
        manifestUrl = manifest.transportUrl,
        resource = "stream",
        type = type,
        id = videoId,
    )
    streamFetchLog.d { "Fetching streams from: $url" }
    return runCatchingUnlessCancelled {
        StreamParser.parse(
            payload = fetchAddonResponseText(url = url, forceRefresh = forceRefresh),
            addonName = addonName,
            addonId = addonId,
            addonLogo = manifest.logoUrl,
        )
    }.fold(
        onSuccess = { streams ->
            streamFetchLog.d { "Got ${streams.size} streams from $addonName" }
            AddonStreamGroup(addonName, addonId, streams, isLoading = false)
        },
        onFailure = { error ->
            streamFetchLog.w(error) { "Failed to fetch streams from $addonName" }
            AddonStreamGroup(addonName, addonId, emptyList(), isLoading = false, error = error.message)
        },
    )
}

/**
 * One video's streams from every enabled addon at once, as the streams list shows them and in the user's addon
 * order; plugins and servers are not asked.
 */
internal suspend fun fetchInstalledAddonStreams(type: String, videoId: String): List<AddonStreamGroup> {
    val targets = AddonRepository.uiState.value.addons.enabledAddons().streamAddonTargets(type, videoId)
    val rules = StreamBadgeSettingsRepository.snapshot()
    val debridSettings = DebridSettingsRepository.snapshot()
    val groups = coroutineScope {
        targets.map { target ->
            async { target.fetchStreamGroup(type, videoId).presented(rules, debridSettings) }
        }.awaitAll()
    }
    return StreamAutoPlaySelector.orderAddonStreams(groups, installedOrder = targets.map { it.addonName })
}

/** The group as the streams list shows it: with the user's badges and debrid stream formatting. */
internal fun AddonStreamGroup.presented(rules: StreamBadgeRules, debridSettings: DebridSettings): AddonStreamGroup {
    val badgeGroup = StreamBadgePresentation.apply(groups = listOf(this), rules = rules).firstOrNull() ?: this
    return DebridStreamPresentation.apply(groups = listOf(badgeGroup), settings = debridSettings).firstOrNull()
        ?: badgeGroup
}

internal data class PluginProviderGroup(
    val addonId: String,
    val addonName: String,
    val scrapers: List<PluginScraper>,
)

internal sealed interface StreamLoadCompletion {
    data class Addon(val group: AddonStreamGroup) : StreamLoadCompletion
    data class PluginScraper(
        val addonId: String,
        val streams: List<StreamItem>,
        val error: String?,
    ) : StreamLoadCompletion
}

internal fun List<PluginScraper>.toPluginProviderGroups(
    repositories: List<PluginRepositoryItem>,
    groupByRepository: Boolean,
): List<PluginProviderGroup> {
    if (!groupByRepository) {
        return map { scraper ->
            PluginProviderGroup(
                addonId = "plugin:${scraper.id}",
                addonName = scraper.name,
                scrapers = listOf(scraper),
            )
        }
    }

    val repoNameByUrl = repositories.associate { it.manifestUrl to it.name }
    return groupBy { it.repositoryUrl }
        .map { (repositoryUrl, scrapers) ->
            PluginProviderGroup(
                addonId = "plugin-repo:${repositoryUrl.lowercase()}",
                addonName = repoNameByUrl[repositoryUrl].orEmpty().ifBlank { repositoryUrl.fallbackRepositoryLabel() },
                scrapers = scrapers.sortedBy { it.name.lowercase() },
            )
        }
        .sortedBy { it.addonName.lowercase() }
}

internal fun List<AddonStreamGroup>.toEmptyStateReason(anyLoading: Boolean): StreamsEmptyStateReason? {
    if (anyLoading || any { it.streams.isNotEmpty() }) {
        return null
    }

    return if (isNotEmpty() && all { !it.error.isNullOrBlank() }) {
        StreamsEmptyStateReason.StreamFetchFailed
    } else {
        StreamsEmptyStateReason.NoStreamsFound
    }
}

internal suspend fun <T> runCatchingUnlessCancelled(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        Result.failure(error)
    }

internal fun PluginRuntimeResult.toStreamItem(
    scraper: PluginScraper,
    addonName: String = scraper.name,
    addonId: String = "plugin:${scraper.id}",
    includeScraperNameInSubtitle: Boolean = false,
): StreamItem {
    val subtitleParts = listOfNotNull(
        scraper.name.takeIf { includeScraperNameInSubtitle && it.isNotBlank() },
        quality?.takeIf { it.isNotBlank() },
        size?.takeIf { it.isNotBlank() },
        language?.takeIf { it.isNotBlank() },
    )
    val requestHeaders = headers
        .orEmpty()
        .mapNotNull { (key, value) ->
            val headerName = key.trim()
            val headerValue = value.trim()
            if (headerName.isBlank() || headerValue.isBlank() || headerName.equals("Range", ignoreCase = true)) {
                null
            } else {
                headerName to headerValue
            }
        }
        .toMap()

    return StreamItem(
        name = name ?: title,
        description = subtitleParts.joinToString(" • ").ifBlank { null },
        url = url,
        infoHash = infoHash,
        sourceName = scraper.name,
        addonName = addonName,
        addonId = addonId,
        streamType = normalizeStreamType(type),
        behaviorHints = if (requestHeaders.isEmpty()) {
            StreamBehaviorHints()
        } else {
            StreamBehaviorHints(
                notWebReady = true,
                proxyHeaders = StreamProxyHeaders(request = requestHeaders),
            )
        },
        externalSubtitles = subtitles?.map {
            StreamSubtitle(
                url = it.url,
                language = it.language,
                name = it.name,
                headers = it.headers
            )
        } ?: emptyList()
    )
}

internal fun List<StreamItem>.sortedForGroupedDisplay(): List<StreamItem> =
    sortedWith(
        compareBy<StreamItem>(
            { it.sourceName.orEmpty().lowercase() },
            { it.streamLabel.lowercase() },
            { it.streamSubtitle.orEmpty().lowercase() },
        ),
    )

private fun String.fallbackRepositoryLabel(): String {
    val withoutQuery = substringBefore("?")
    val withoutManifest = withoutQuery.removeSuffix("/manifest.json")
    val host = withoutManifest.substringAfter("://", withoutManifest).substringBefore('/')
    return host.ifBlank {
        withoutManifest.substringAfterLast('/').ifBlank {
            runBlocking { getString(Res.string.streams_plugin_repository_fallback) }
        }
    }
}
