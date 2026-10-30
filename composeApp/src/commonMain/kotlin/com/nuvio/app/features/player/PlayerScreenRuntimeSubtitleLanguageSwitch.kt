package com.nuvio.app.features.player

import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.compose_action_off
import nuvio.composeapp.generated.resources.compose_player_built_in
import nuvio.composeapp.generated.resources.compose_player_subtitle_exact_match
import nuvio.composeapp.generated.resources.compose_player_subtitle_switch_missing
import nuvio.composeapp.generated.resources.compose_player_subtitles
import org.jetbrains.compose.resources.getString

// The language switch (desktop key J) flips the subtitles between the spoken language and the
// user's own one (the preferred subtitle language), for example German and English while learning
// German. Pressing it again returns to exactly the subtitle and delay shown before. Switches are
// not saved as the item's subtitle preference: they are a quick look, the panel stays the way to
// change the subtitle for good.

internal sealed interface SubtitleChoice {
    data object Off : SubtitleChoice
    data class BuiltIn(val index: Int) : SubtitleChoice
    data class Addon(val selectionKey: String) : SubtitleChoice
}

/** What a language switch replaced, so the next switch on the same playback can put it back. */
internal data class SubtitleLanguageSwitch(
    val playbackIdentity: String,
    val shown: SubtitleChoice,
    val previous: SubtitleChoice,
    val previousDelayMs: Int,
)

/**
 * The language to switch to: the spoken one while the user's own language is shown, otherwise
 * the user's own one. Null when there is no other language to show.
 */
internal fun subtitleSwitchTargetLanguage(
    shownLanguage: String?,
    spokenLanguage: String?,
    ownLanguage: String?,
): String? {
    fun String?.shows(language: String?) =
        this != null && language != null && SubtitleLanguageMatching.matchesLanguageCode(this, language)
    val target = if (shownLanguage.shows(ownLanguage)) spokenLanguage else ownLanguage ?: spokenLanguage
    return target?.takeUnless { shownLanguage.shows(it) }
}

/**
 * The best subtitle in [language], in sync with the playing file first: a full built-in track,
 * then an addon subtitle the addon matched by the video hash, then any other addon subtitle.
 */
internal fun findSubtitleForLanguageSwitch(
    tracks: List<SubtitleTrack>,
    addonSubtitles: List<AddonSubtitle>,
    language: String,
): SubtitleChoice? {
    val builtInIndex = findBestInternalSubtitleTrackIndex(tracks, listOf(language), normalOnly = true)
    if (builtInIndex >= 0) return SubtitleChoice.BuiltIn(tracks[builtInIndex].index)
    return addonSubtitles.preferringVideoHashMatches()
        .firstOrNull { subtitle ->
            !addonSubtitleIsForced(subtitle) &&
                SubtitleLanguageMatching.matchesLanguageCode(subtitle.language, language)
        }
        ?.let { SubtitleChoice.Addon(it.selectionKey) }
}

private val PlayerScreenRuntime.shownSubtitleTrack: SubtitleTrack?
    get() = if (useCustomSubtitles) {
        null
    } else {
        subtitleTracks.firstOrNull { it.index == selectedSubtitleIndex } ?: subtitleTracks.firstOrNull { it.isSelected }
    }

private val PlayerScreenRuntime.shownSubtitleChoice: SubtitleChoice
    get() = selectedAddonSubtitle?.let { SubtitleChoice.Addon(it.selectionKey) }
        ?: shownSubtitleTrack?.let { SubtitleChoice.BuiltIn(it.index) }
        ?: SubtitleChoice.Off

private val PlayerScreenRuntime.spokenLanguage: String?
    get() = (audioTracks.firstOrNull { it.index == selectedAudioIndex } ?: audioTracks.firstOrNull { it.isSelected })
        ?.let { track ->
            SubtitleLanguageMatching.detectTrackLanguageVariant(track.language, track.label, track.id)
                .takeIf { it.isNotBlank() }
        }
        ?: contentLanguage

private val PlayerScreenRuntime.ownSubtitleLanguage: String?
    get() = resolvePreferredSubtitleLanguageTargets(
        preferredSubtitleLanguage = playerSettingsUiState.preferredSubtitleLanguage,
        secondaryPreferredSubtitleLanguage = playerSettingsUiState.secondaryPreferredSubtitleLanguage,
        deviceLanguages = DeviceLanguagePreferences.preferredLanguageCodes(),
    ).firstOrNull()

internal fun PlayerScreenRuntime.switchSubtitleLanguage() {
    val shown = shownSubtitleChoice
    val switch = subtitleLanguageSwitch
    if (switch != null && switch.playbackIdentity == activePlaybackIdentity && switch.shown == shown) {
        subtitleLanguageSwitch = null
        showSubtitleChoice(switch.previous)
        applyStartingSubtitleDelayMs(switch.previousDelayMs)
        announceSubtitleChoice(switch.previous)
        return
    }

    val shownLanguage = selectedAddonSubtitle?.language ?: shownSubtitleTrack?.language
    val targetLanguage = subtitleSwitchTargetLanguage(shownLanguage, spokenLanguage, ownSubtitleLanguage) ?: return
    val target = findSubtitleForLanguageSwitch(subtitleTracks, addonSubtitles, targetLanguage)
    if (target == null) {
        scope.launch {
            showPlayerNotification(
                getString(Res.string.compose_player_subtitle_switch_missing, getLanguageLabelForCode(targetLanguage)),
            )
        }
        return
    }
    subtitleLanguageSwitch = SubtitleLanguageSwitch(
        playbackIdentity = activePlaybackIdentity,
        shown = target,
        previous = shown,
        previousDelayMs = subtitleDelayMs,
    )
    showSubtitleChoice(target)
    // Built-in and hash-matched subtitles are timed for this file; others start without a delay too.
    applyStartingSubtitleDelayMs(0)
    announceSubtitleChoice(target)
}

private fun PlayerScreenRuntime.showSubtitleChoice(choice: SubtitleChoice) {
    isUserExplicitSubtitleSelection = true
    preferredSubtitleSelectionApplied = true
    when (choice) {
        SubtitleChoice.Off -> hideSubtitles()
        is SubtitleChoice.BuiltIn -> showBuiltInSubtitleTrack(choice.index)
        is SubtitleChoice.Addon -> addonSubtitles.findSelectedAddon(choice.selectionKey)
            ?.let { showAddonSubtitle(it.selectionKey, it.url) }
            ?: hideSubtitles()
    }
}

private fun PlayerScreenRuntime.announceSubtitleChoice(choice: SubtitleChoice) {
    val track = (choice as? SubtitleChoice.BuiltIn)?.let { builtIn -> subtitleTracks.firstOrNull { it.index == builtIn.index } }
    val addon = (choice as? SubtitleChoice.Addon)?.let { addonSubtitles.findSelectedAddon(it.selectionKey) }
    scope.launch {
        val message = when {
            track != null -> {
                val language = track.language?.let { getLanguageLabelForCode(it) } ?: track.label
                "$language · ${getString(Res.string.compose_player_built_in)}"
            }
            addon != null -> {
                val source = if (addon.isVideoHashMatch) {
                    getString(Res.string.compose_player_subtitle_exact_match)
                } else {
                    addon.addonName ?: addon.display
                }
                "${getLanguageLabelForCode(addon.language)} · $source"
            }
            else -> "${getString(Res.string.compose_player_subtitles)} · ${getString(Res.string.compose_action_off)}"
        }
        showPlayerNotification(message)
    }
}

private fun PlayerScreenRuntime.showPlayerNotification(message: String) {
    playerNotificationMessage = message
    playerNotificationToken += 1L
}
