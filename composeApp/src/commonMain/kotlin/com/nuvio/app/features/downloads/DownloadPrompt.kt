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
import org.jetbrains.compose.resources.stringResource

/**
 * Follows the download the repository prompts for (one just started, finished or failed) with its
 * live progress; tapping it opens the Downloads tab and dismissing it leaves the download running.
 */
@Composable
fun DownloadPrompt(
    enabled: Boolean,
    onOpenDownloads: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by DownloadsRepository.uiState.collectAsStateWithLifecycle()
    val promptedDownloadId by DownloadsRepository.promptedDownloadId.collectAsStateWithLifecycle()
    // Keeps showing the last download while the prompt slides out after a dismissal.
    var shownDownloadId by remember { mutableStateOf(promptedDownloadId) }
    LaunchedEffect(promptedDownloadId) {
        promptedDownloadId?.let { shownDownloadId = it }
    }
    val shownItem = uiState.items.firstOrNull { it.id == (promptedDownloadId ?: shownDownloadId) }

    NuvioFloatingPrompt(
        visible = enabled && promptedDownloadId != null && shownItem != null,
        imageUrl = shownItem?.poster ?: shownItem?.rowImageUrl,
        label = shownItem?.let { downloadStatusText(it) }.orEmpty(),
        title = shownItem?.title.orEmpty(),
        subtitle = shownItem?.let { downloadDisplaySubtitle(item = it, displayTitle = it.title) }.orEmpty(),
        progressFraction = shownItem?.progressFraction ?: 0f,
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
