package com.nuvio.app.features.downloads

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.i18n.localizedByteUnit
import com.nuvio.app.core.ui.NuvioAsyncImage
import com.nuvio.app.core.ui.NuvioPosterCard
import com.nuvio.app.core.ui.NuvioScreen
import com.nuvio.app.core.ui.NuvioScreenHeader
import com.nuvio.app.core.ui.NuvioStatusModal
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.rememberPosterCardStyleUiState
import com.nuvio.app.core.ui.themePalette
import com.nuvio.app.features.home.components.HomeEmptyStateCard
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** The downloads of one show (by season) or movie, opened from its card in the Library. */
@Composable
fun DownloadShowScreen(
    showId: String,
    title: String,
    onBack: () -> Unit,
    onOpenDownload: (DownloadItem) -> Unit,
) {
    val uiState by remember {
        DownloadsRepository.ensureLoaded()
        DownloadsRepository.uiState
    }.collectAsStateWithLifecycle()
    var downloadPendingDeletionId by rememberSaveable { mutableStateOf<String?>(null) }
    val seasons = remember(uiState.items, showId) {
        uiState.items
            .filter { it.parentMetaId == showId }
            .groupedBySeason()
    }

    NuvioScreen {
        stickyHeader {
            NuvioScreenHeader(
                title = title,
                onBack = onBack,
                actions = { DownloadsFolderButton() },
            )
        }

        if (seasons.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 40.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(Res.string.downloads_empty_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        seasons.forEach { (seasonNumber, entries) ->
            if (seasonNumber != null) {
                item(key = "season:$seasonNumber") {
                    DownloadsSectionTitle(
                        if (seasonNumber == 0) {
                            stringResource(Res.string.episodes_specials)
                        } else {
                            stringResource(Res.string.episodes_season, seasonNumber)
                        },
                    )
                }
            }
            items(
                items = entries,
                key = { it.id },
            ) { item ->
                DownloadRow(
                    item = item,
                    onOpen = { onOpenDownload(item) },
                    onDelete = { downloadPendingDeletionId = item.id },
                )
            }
        }
    }

    DownloadDeleteConfirmation(
        downloadId = downloadPendingDeletionId,
        onDismiss = { downloadPendingDeletionId = null },
    )
}

/** The Downloads tab of the Library: running downloads, then a poster card per movie and show. */
internal fun LazyListScope.downloadsLibraryContent(
    uiState: DownloadsUiState,
    horizontalPadding: Dp,
    onOpenDownload: (DownloadItem) -> Unit,
    onOpenGroup: (DownloadGroup) -> Unit,
    onDeleteDownload: (String) -> Unit,
) {
    if (uiState.items.isEmpty()) {
        item(key = "downloads:empty") {
            HomeEmptyStateCard(
                modifier = Modifier.padding(horizontal = horizontalPadding),
                title = stringResource(Res.string.downloads_empty_title),
                message = stringResource(Res.string.downloads_empty_message),
            )
        }
        return
    }

    val activeItems = uiState.activeItems
    if (activeItems.isNotEmpty()) {
        item(key = "downloads:active:title") {
            DownloadsSectionTitle(
                title = stringResource(Res.string.downloads_section_active),
                modifier = Modifier.padding(horizontal = horizontalPadding),
            )
        }
        items(
            items = activeItems,
            key = { "downloads:active:${it.id}" },
        ) { item ->
            DownloadRow(
                item = item,
                onOpen = { onOpenDownload(item) },
                onDelete = { onDeleteDownload(item.id) },
                modifier = Modifier.padding(horizontal = horizontalPadding),
            )
        }
    }

    val groups = uiState.items.groupedByTitle()
    downloadPosterSection(
        key = "movies",
        title = Res.string.downloads_section_movies,
        groups = groups.filterNot(DownloadGroup::isShow),
        horizontalPadding = horizontalPadding,
        onOpenGroup = onOpenGroup,
    )
    downloadPosterSection(
        key = "shows",
        title = Res.string.downloads_section_shows,
        groups = groups.filter(DownloadGroup::isShow),
        horizontalPadding = horizontalPadding,
        onOpenGroup = onOpenGroup,
    )
}

private fun LazyListScope.downloadPosterSection(
    key: String,
    title: StringResource,
    groups: List<DownloadGroup>,
    horizontalPadding: Dp,
    onOpenGroup: (DownloadGroup) -> Unit,
) {
    if (groups.isEmpty()) return
    item(key = "downloads:$key:title") {
        DownloadsSectionTitle(
            title = stringResource(title),
            modifier = Modifier.padding(horizontal = horizontalPadding),
        )
    }
    item(key = "downloads:$key") {
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            groups.forEach { group ->
                key(group.parentMetaId) {
                    NuvioPosterCard(
                        title = group.title,
                        imageUrl = group.poster,
                        detailLine = downloadGroupDetail(group),
                        onClick = { onOpenGroup(group) },
                        overlay = {
                            if (group.isDownloading) {
                                DownloadingBadge(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(NuvioTokens.Space.s6),
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun downloadGroupDetail(group: DownloadGroup): String? {
    if (group.isShow) return pluralStringResource(Res.plurals.downloads_episodes, group.items.size, group.items.size)
    val movie = group.items.first()
    return if (movie.status == DownloadStatus.Completed) {
        formatBytes(movie.totalBytes ?: movie.downloadedBytes)
    } else {
        null
    }
}

@Composable
private fun DownloadingBadge(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(NuvioTokens.Icon.lg)
            .clip(MaterialTheme.nuvio.shapes.avatar)
            .background(Color.Black.copy(alpha = 0.6f)),
        contentAlignment = Alignment.Center,
    ) {
        FlowingDownloadIcon(modifier = Modifier.size(NuvioTokens.Icon.sm))
    }
}

/** The download arrow with the accent gradient running through it while a download runs. */
@Composable
private fun FlowingDownloadIcon(modifier: Modifier = Modifier) {
    val palette = MaterialTheme.themePalette
    val dimAlpha = MaterialTheme.nuvio.opacity.overlayLight
    val colors = palette.accentGradient.takeIf { it.size >= 2 }
        ?: listOf(palette.secondary, palette.secondary.copy(alpha = dimAlpha))
    val phase by rememberInfiniteTransition(label = "downloadsFlow").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 1600, easing = LinearEasing)),
        label = "downloadsFlowPhase",
    )
    Icon(
        imageVector = Icons.Rounded.Download,
        contentDescription = stringResource(Res.string.downloads_cd_downloading),
        modifier = modifier
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val offset = phase * size.height * 2f
                drawRect(
                    brush = Brush.linearGradient(
                        colors = colors,
                        start = Offset(0f, offset),
                        end = Offset(0f, offset + size.height),
                        tileMode = TileMode.Mirror,
                    ),
                    blendMode = BlendMode.SrcIn,
                )
            },
        tint = Color.White,
    )
}

@Composable
internal fun DownloadsFolderButton() {
    val openDownloadsDirectoryFailedText = stringResource(Res.string.downloads_open_directory_failed)
    IconButton(
        onClick = {
            if (!DownloadsPlatformDownloader.openDownloadsDirectory()) {
                NuvioToastController.show(openDownloadsDirectoryFailedText)
            }
        },
    ) {
        Icon(
            imageVector = Icons.Rounded.Folder,
            contentDescription = stringResource(Res.string.downloads_open_directory),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun DownloadDeleteConfirmation(
    downloadId: String?,
    onDismiss: () -> Unit,
) {
    if (downloadId == null) return
    NuvioStatusModal(
        title = stringResource(Res.string.action_delete_confirm_title),
        message = stringResource(Res.string.action_delete_confirm_message),
        isVisible = true,
        destructive = true,
        confirmText = stringResource(Res.string.action_yes),
        dismissText = stringResource(Res.string.action_no),
        onConfirm = {
            DownloadsRepository.cancelDownload(downloadId)
            onDismiss()
        },
        onDismiss = onDismiss,
    )
}

@Composable
private fun DownloadRow(
    item: DownloadItem,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val displayTitle = item.displayTitle()
    val displaySubtitle = downloadDisplaySubtitle(
        item = item,
        displayTitle = displayTitle,
    )
    val cardShape = RoundedCornerShape(rememberPosterCardStyleUiState().cornerRadiusDp.dp)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .border(
                width = 1.dp,
                color = Color.White.copy(alpha = 0.1f),
                shape = cardShape,
            )
            .clickable(enabled = item.isPlayable, onClick = onOpen),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .width(144.dp)
                .height(81.dp)
                .background(MaterialTheme.colorScheme.surface),
        ) {
            item.rowImageUrl?.let { imageUrl ->
                NuvioAsyncImage(
                    model = imageUrl,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = displayTitle,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (displaySubtitle.isNotBlank()) {
                Text(
                    text = displaySubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = listOfNotNull(downloadStatusText(item), downloadLanguagesText(item)).joinToString(" • "),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            if (item.status == DownloadStatus.Downloading) {
                Spacer(modifier = Modifier.height(4.dp))
                if (item.totalBytes != null && item.totalBytes > 0L) {
                    LinearProgressIndicator(
                        progress = { item.progressFraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        val actionTint = MaterialTheme.nuvio.colors.textPrimary
        Row(
            modifier = Modifier.padding(end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when (item.status) {
                DownloadStatus.Downloading -> {
                    IconButton(onClick = { DownloadsRepository.pauseDownload(item.id) }) {
                        Icon(
                            imageVector = Icons.Rounded.Pause,
                            contentDescription = stringResource(Res.string.compose_action_pause),
                            tint = actionTint,
                        )
                    }
                }
                DownloadStatus.Paused -> {
                    IconButton(onClick = { DownloadsRepository.resumeDownload(item.id) }) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = stringResource(Res.string.action_resume),
                            tint = actionTint,
                        )
                    }
                }
                DownloadStatus.Failed -> {
                    IconButton(onClick = { DownloadsRepository.retryDownload(item.id) }) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = stringResource(Res.string.action_retry),
                            tint = actionTint,
                        )
                    }
                }
                DownloadStatus.Completed -> {
                    IconButton(onClick = onOpen) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = stringResource(Res.string.action_play),
                            tint = actionTint,
                        )
                    }
                }
            }
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Rounded.Delete,
                    contentDescription = stringResource(Res.string.action_delete),
                    tint = actionTint,
                )
            }
        }
    }
}

private fun DownloadItem.displayTitle(): String =
    if (isEpisode) {
        episodeTitle?.trim()?.takeIf { it.isNotBlank() } ?: title
    } else {
        title
    }

@Composable
internal fun downloadDisplaySubtitle(
    item: DownloadItem,
    displayTitle: String,
): String {
    val seasonNumber = item.seasonNumber
    val episodeNumber = item.episodeNumber
    if (seasonNumber == null || episodeNumber == null) {
        return item.displaySubtitle
    }

    val episodeCode = stringResource(
        Res.string.compose_player_episode_code_full,
        seasonNumber,
        episodeNumber,
    )
    return listOf(
        episodeCode,
        item.episodeTitle?.trim().orEmpty().takeIf { it.isNotBlank() && it != displayTitle },
        item.title.trim().takeIf { it.isNotBlank() && it != displayTitle },
    ).filterNotNull().joinToString(" • ")
}

@Composable
private fun DownloadsSectionTitle(
    title: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = title,
        modifier = modifier.padding(top = 8.dp),
        style = MaterialTheme.typography.titleLarge,
        color = MaterialTheme.nuvio.colors.textPrimary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun downloadStatusText(item: DownloadItem): String {
    val size = if (item.totalBytes != null && item.totalBytes > 0L) {
        "${formatBytes(item.downloadedBytes)} / ${formatBytes(item.totalBytes)}"
    } else {
        formatBytes(item.downloadedBytes)
    }

    return when (item.status) {
        DownloadStatus.Downloading -> stringResource(Res.string.downloads_status_downloading, size)
        DownloadStatus.Paused -> stringResource(Res.string.downloads_status_paused, size)
        DownloadStatus.Completed -> stringResource(
            Res.string.downloads_status_completed,
            formatBytes(item.totalBytes ?: item.downloadedBytes),
        )
        DownloadStatus.Failed -> item.errorMessage ?: stringResource(Res.string.downloads_status_failed)
    }
}

/**
 * The languages a finished download plays with, e.g. "Audio DE, EN • Subs EN, FR +12 • Forced DE". Forced subtitles
 * get their own part: they translate only the foreign-language lines and signs of the audio in their language.
 * Regional variants count as their language. A file can carry dozens of built-in subtitles, so subtitles name only
 * the user's own languages (the ones the download saved, and the audio's) and count the rest.
 */
@Composable
private fun downloadLanguagesText(item: DownloadItem): String? {
    val languages = item.languages ?: return null
    val own = (item.subtitleLanguages.orEmpty() + languages.audio).map(::baseLanguage).toSet()
    return listOfNotNull(
        languages.audio.languageSummary(own)?.let { stringResource(Res.string.downloads_audio_languages, it) },
        languages.subtitles.languageSummary(own)?.let { stringResource(Res.string.downloads_subtitle_languages, it) },
        languages.forcedSubtitles.languageSummary(own)
            ?.let { stringResource(Res.string.downloads_forced_subtitle_languages, it) },
    ).takeIf { it.isNotEmpty() }?.joinToString(" • ")
}

/** "EN, ES +31": only the [own] base languages (the first [ShownOtherLanguages] when none is there), then how many more. */
internal fun List<String>.languageSummary(own: Set<String>): String? {
    val all = map(::baseLanguage).distinct().takeIf { it.isNotEmpty() } ?: return null
    val shown = all.filter { it in own }.ifEmpty { all.take(ShownOtherLanguages) }
    val codes = shown.joinToString(", ") { it.uppercase() }
    return if (all.size > shown.size) "$codes +${all.size - shown.size}" else codes
}

private const val ShownOtherLanguages = 3

private fun baseLanguage(code: String): String = code.substringBefore('-').lowercase()

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 ${localizedByteUnit("B")}"
    val kib = 1024.0
    val mib = kib * 1024.0
    val gib = mib * 1024.0
    val value = bytes.toDouble()
    return when {
        value >= gib -> "${((value / gib) * 10.0).toInt() / 10.0} ${localizedByteUnit("GB")}"
        value >= mib -> "${((value / mib) * 10.0).toInt() / 10.0} ${localizedByteUnit("MB")}"
        value >= kib -> "${((value / kib) * 10.0).toInt() / 10.0} ${localizedByteUnit("KB")}"
        else -> "$bytes ${localizedByteUnit("B")}"
    }
}
