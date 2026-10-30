package com.nuvio.app.features.downloads

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogOption
import com.nuvio.app.core.ui.DialogSurface
import com.nuvio.app.core.ui.NuvioLoadingIndicator
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.player.DeviceLanguagePreferences
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.player.SubtitleLanguageMatching
import com.nuvio.app.features.player.addonSubtitleRequests
import com.nuvio.app.features.player.languageLabelResForCode
import com.nuvio.app.features.player.normalizeLanguageCode
import com.nuvio.app.features.player.resolveContentLanguage
import com.nuvio.app.features.player.resolvePreferredSubtitleLanguageTargets
import com.nuvio.app.features.streams.StreamItem
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_cancel
import nuvio.composeapp.generated.resources.downloads_subtitles_title
import nuvio.composeapp.generated.resources.streams_download_file
import org.jetbrains.compose.resources.stringResource

/**
 * Asks which subtitle languages to save with a download. The languages the user reads (and the title's own) start
 * ticked; when no subtitles are available the download starts right away. Forced subtitles are not a choice here:
 * they are saved in every language.
 */
@Composable
internal fun DownloadSubtitleLanguagesDialog(
    contentType: String,
    videoId: String,
    parentMetaType: String,
    parentMetaId: String,
    stream: StreamItem,
    onDownload: (subtitleLanguages: List<String>?) -> Unit,
    onDismiss: () -> Unit,
) {
    var languages by remember { mutableStateOf<List<String>?>(null) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    val currentOnDownload by rememberUpdatedState(onDownload)
    LaunchedEffect(stream) {
        val available = downloadSubtitleLanguageOptions(
            DownloadSubtitles.available(addonSubtitleRequests(contentType, videoId), stream.externalSubtitles),
        )
        if (available.isEmpty()) {
            currentOnDownload(null)
            return@LaunchedEffect
        }
        val settings = PlayerSettingsRepository.uiState.value
        val meta = MetaDetailsRepository.peek(parentMetaType, parentMetaId)
        val preferredLanguages = resolvePreferredSubtitleLanguageTargets(
            preferredSubtitleLanguage = settings.preferredSubtitleLanguage,
            secondaryPreferredSubtitleLanguage = settings.secondaryPreferredSubtitleLanguage,
            deviceLanguages = DeviceLanguagePreferences.preferredLanguageCodes(),
        ) + listOfNotNull(resolveContentLanguage(meta?.language, meta?.country))
        selected = defaultDownloadSubtitleLanguages(available, preferredLanguages)
        languages = available.sortedByDescending { it in selected }
    }

    DialogSurface(
        onDismissRequest = onDismiss,
        modifier = Modifier.heightIn(max = 560.dp),
        title = stringResource(Res.string.downloads_subtitles_title),
    ) {
        val options = languages
        if (options == null) {
            NuvioLoadingIndicator(modifier = Modifier.align(Alignment.CenterHorizontally))
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(options, key = { it }) { language ->
                    val isSelected = language in selected
                    DialogOption(
                        text = languageLabelResForCode(language)?.let { stringResource(it) } ?: language,
                        selected = isSelected,
                        role = Role.Checkbox,
                        onClick = { selected = if (isSelected) selected - language else selected + language },
                    )
                }
            }
        }
        DialogButtons {
            DialogButton(
                text = stringResource(Res.string.action_cancel),
                onClick = onDismiss,
            )
            DialogButton(
                text = stringResource(Res.string.streams_download_file),
                onClick = { options?.let { all -> onDownload(all.filter { it in selected }) } },
                style = DialogButtonStyle.Primary,
                enabled = options != null,
            )
        }
    }
}

/** The languages with a full subtitle to save. */
internal fun downloadSubtitleLanguageOptions(subtitles: List<SavableSubtitle>): List<String> =
    subtitles.filterNot { it.isForced }.mapNotNull { normalizeLanguageCode(it.subtitle.language) }.distinct()

internal fun defaultDownloadSubtitleLanguages(options: List<String>, preferredLanguages: List<String>): Set<String> =
    options.filterTo(mutableSetOf()) { option ->
        preferredLanguages.any { SubtitleLanguageMatching.matchesLanguageCode(option, it) }
    }
