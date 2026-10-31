package com.nuvio.app.features.downloads

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.NuvioFloatingPrompt
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_close
import nuvio.composeapp.generated.resources.compose_settings_root_downloads_title
import nuvio.composeapp.generated.resources.downloads_batch_progress
import nuvio.composeapp.generated.resources.downloads_episodes
import nuvio.composeapp.generated.resources.episodes_season
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Follows the download the repository prompts for (one just started, finished or failed), or the batch of
 * episodes it belongs to, with its live progress; tapping it opens the Downloads tab and dismissing it leaves
 * the downloads running.
 */
@Composable
fun DownloadPrompt(
    enabled: Boolean,
    onOpenDownloads: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by DownloadsRepository.uiState.collectAsStateWithLifecycle()
    val promptedDownloadIds by DownloadsRepository.promptedDownloadIds.collectAsStateWithLifecycle()
    // Keeps showing the last downloads while the prompt slides out after a dismissal.
    var shownDownloadIds by remember { mutableStateOf(promptedDownloadIds) }
    LaunchedEffect(promptedDownloadIds) {
        if (promptedDownloadIds.isNotEmpty()) shownDownloadIds = promptedDownloadIds
    }
    val shownIds = promptedDownloadIds.ifEmpty { shownDownloadIds }
    val shownItems = uiState.items.filter { it.id in shownIds }
    val firstItem = shownItems.firstOrNull()

    NuvioFloatingPrompt(
        visible = enabled && promptedDownloadIds.isNotEmpty() && firstItem != null,
        imageUrl = firstItem?.poster ?: firstItem?.rowImageUrl,
        label = when {
            shownItems.size > 1 -> stringResource(
                Res.string.downloads_batch_progress,
                shownItems.count { it.status == DownloadStatus.Completed },
                shownItems.size,
            )
            firstItem != null -> downloadStatusText(firstItem)
            else -> ""
        },
        title = firstItem?.title.orEmpty(),
        subtitle = when {
            shownItems.size > 1 -> downloadBatchSubtitle(shownItems)
            firstItem != null -> downloadDisplaySubtitle(item = firstItem, displayTitle = firstItem.title)
            else -> ""
        },
        progressFraction = if (shownItems.isEmpty()) {
            0f
        } else {
            shownItems.sumOf { item ->
                if (item.status == DownloadStatus.Completed) 1.0 else item.progressFraction.toDouble()
            }.toFloat() / shownItems.size
        },
        actionLabel = stringResource(Res.string.compose_settings_root_downloads_title),
        actionIcon = Icons.Rounded.Download,
        plainActionIcon = true,
        dismissLabel = stringResource(Res.string.action_close),
        onAction = {
            DownloadsRepository.dismissPrompt()
            onOpenDownloads()
        },
        onDismiss = DownloadsRepository::dismissPrompt,
        modifier = modifier,
    )
}

/** "Season 2 • 10 episodes" for a batch of one season's episodes, else just the episode count. */
@Composable
private fun downloadBatchSubtitle(items: List<DownloadItem>): String {
    val episodes = pluralStringResource(Res.plurals.downloads_episodes, items.size, items.size)
    val season = items.mapTo(mutableSetOf()) { it.seasonNumber }.singleOrNull() ?: return episodes
    return "${stringResource(Res.string.episodes_season, season)} • $episodes"
}
