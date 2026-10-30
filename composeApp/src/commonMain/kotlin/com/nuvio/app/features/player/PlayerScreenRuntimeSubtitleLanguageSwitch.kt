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
// user's own ones (the preferred subtitle languages), for example German and English while learning
// German. Pressing it again returns to exactly the subtitle and delay shown before. A subtitle in
// the spoken language is saved as the item's subtitle, like a pick in the panel, so the next
// episode starts with it; one in the user's own language is a quick look and is not saved.
// Forced and signs/songs tracks only cover part of the dialogue: the switch never shows them and
// treats one that is shown like no subtitle.

internal sealed interface SubtitleChoice {
    data object Off : SubtitleChoice
    data class BuiltIn(val index: Int) : SubtitleChoice
    data class Addon(val selectionKey: String) : SubtitleChoice
}

/**
 * What a language switch replaced, so the next switch on the same playback can put it back; no
 * [previous] when it replaced a partial subtitle.
 */
internal data class SubtitleLanguageSwitch(
    val playbackIdentity: String,
    val shown: SubtitleChoice,
    val previous: SubtitleChoice?,
    val previousDelayMs: Int,
)

/**
 * The languages to switch to, best first: the spoken one while one of the user's own languages is
 * shown, otherwise the user's own ones (the spoken one when there are none).
 */
internal fun subtitleSwitchTargetLanguages(
    shownLanguage: String?,
    spokenLanguage: String?,
    ownLanguages: List<String>,
): List<String> {
    fun String?.isIn(language: String) =
        this != null && SubtitleLanguageMatching.matchesLanguageCode(this, language)
    val showsOwn = ownLanguages.any { shownLanguage.isIn(it) }
    val targets = if (showsOwn) listOfNotNull(spokenLanguage) else ownLanguages.ifEmpty { listOfNotNull(spokenLanguage) }
    return targets.filterNot { target -> shownLanguage.isIn(target) || (showsOwn && ownLanguages.any { target.isIn(it) }) }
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

/** A forced or signs/songs subtitle is shown: only part of the dialogue has text. */
private val PlayerScreenRuntime.showsPartialSubtitle: Boolean
    get() = selectedAddonSubtitle?.let(::addonSubtitleIsForced)
        ?: shownSubtitleTrack?.let { !it.isFullSubtitleTrack() }
        ?: false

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

private fun PlayerScreenRuntime.isSpokenLanguage(language: String?): Boolean {
    val spoken = spokenLanguage ?: return false
    return language != null && SubtitleLanguageMatching.matchesLanguageCode(language, spoken)
}

/** The preferred subtitle languages, each followed by its base language (en-us, then en). */
private val PlayerScreenRuntime.ownSubtitleLanguages: List<String>
    get() = resolvePreferredSubtitleLanguageTargets(
        preferredSubtitleLanguage = playerSettingsUiState.preferredSubtitleLanguage,
        secondaryPreferredSubtitleLanguage = playerSettingsUiState.secondaryPreferredSubtitleLanguage,
        deviceLanguages = DeviceLanguagePreferences.preferredLanguageCodes(),
    ).flatMap { listOf(it, it.substringBefore('-')) }.distinct()

internal fun PlayerScreenRuntime.switchSubtitleLanguage() {
    val shown = shownSubtitleChoice
    val switch = subtitleLanguageSwitch
    val previous = switch?.previous
    if (previous != null && switch.playbackIdentity == activePlaybackIdentity && switch.shown == shown) {
        subtitleLanguageSwitch = null
        showSubtitleChoice(previous, delayMs = switch.previousDelayMs)
        return
    }

    val shownLanguage = if (showsPartialSubtitle) null else selectedAddonSubtitle?.language ?: shownSubtitleTrack?.language
    val targetLanguages = subtitleSwitchTargetLanguages(shownLanguage, spokenLanguage, ownSubtitleLanguages)
    val target = targetLanguages.firstNotNullOfOrNull { language ->
        findSubtitleForLanguageSwitch(subtitleTracks, addonSubtitles, language)
    }
    if (target == null) {
        val missingLanguage = targetLanguages.firstOrNull() ?: return
        scope.launch {
            showPlayerNotification(
                getString(Res.string.compose_player_subtitle_switch_missing, subtitleLanguageLabel(missingLanguage)),
            )
        }
        return
    }
    // Coming from a partial subtitle there is nothing to return to: the next switch picks a full one.
    subtitleLanguageSwitch = SubtitleLanguageSwitch(
        playbackIdentity = activePlaybackIdentity,
        shown = target,
        previous = shown.takeUnless { showsPartialSubtitle },
        previousDelayMs = subtitleDelayMs,
    )
    // Built-in and hash-matched subtitles are timed for this file; any other one starts without a
    // delay and AutoSync (when on) lines it up with a built-in track of any language.
    showSubtitleChoice(target, delayMs = 0)
}

/** True while [subtitleUrl] is an own-language subtitle a language switch put up for a quick look. */
internal fun PlayerScreenRuntime.isLanguageSwitchPeek(subtitleUrl: String): Boolean {
    val shown = subtitleLanguageSwitch?.shown as? SubtitleChoice.Addon ?: return false
    val subtitle = addonSubtitles.findSelectedAddon(shown.selectionKey) ?: return false
    return subtitle.url == subtitleUrl && !isSpokenLanguage(subtitle.language)
}

private fun PlayerScreenRuntime.showSubtitleChoice(choice: SubtitleChoice, delayMs: Int) {
    isUserExplicitSubtitleSelection = true
    preferredSubtitleSelectionApplied = true
    val track = (choice as? SubtitleChoice.BuiltIn)?.let { builtIn -> subtitleTracks.firstOrNull { it.index == builtIn.index } }
    val addon = (choice as? SubtitleChoice.Addon)?.let { addonSubtitles.findSelectedAddon(it.selectionKey) }
    when {
        track != null -> showBuiltInSubtitleTrack(track.index)
        addon != null -> {
            // Like a pick in the panel: AutoSync loads it and, unless it is an exact match, syncs it
            // when that setting is on. A subtitle it synced before shows at once.
            selectedAddonSubtitleId = addon.selectionKey
            selectedSubtitleIndex = -1
            useCustomSubtitles = true
            attachSelectedAddonSubtitleWithAutoSync(addon.url)
            syncSubtitleTrackSelection(-1)
        }
        else -> hideSubtitles()
    }
    applyStartingSubtitleDelayMs(delayMs)
    when {
        track != null && isSpokenLanguage(track.language) -> persistInternalSubtitlePreference(track)
        addon != null && isSpokenLanguage(addon.language) -> persistAddonSubtitlePreference(addon)
    }
    announceSubtitleChoice(track, addon)
}

private fun PlayerScreenRuntime.announceSubtitleChoice(track: SubtitleTrack?, addon: AddonSubtitle?) {
    scope.launch {
        val message = when {
            track != null -> {
                val language = track.language?.let { subtitleLanguageLabel(it) } ?: track.label
                "$language · ${getString(Res.string.compose_player_built_in)}"
            }
            addon != null -> {
                val source = if (addon.isVideoHashMatch) {
                    getString(Res.string.compose_player_subtitle_exact_match)
                } else {
                    addon.addonName ?: addon.display
                }
                "${subtitleLanguageLabel(addon.language)} · $source"
            }
            else -> "${getString(Res.string.compose_player_subtitles)} · ${getString(Res.string.compose_action_off)}"
        }
        showPlayerNotification(message)
    }
}

/** A regional tag without a name of its own (en-us) is named by its language (English). */
private suspend fun subtitleLanguageLabel(code: String): String =
    getLanguageLabelForCode(code.takeIf { languageLabelResForCode(it) != null } ?: code.substringBefore('-'))

private fun PlayerScreenRuntime.showPlayerNotification(message: String) {
    playerNotificationMessage = message
    playerNotificationToken += 1L
}
