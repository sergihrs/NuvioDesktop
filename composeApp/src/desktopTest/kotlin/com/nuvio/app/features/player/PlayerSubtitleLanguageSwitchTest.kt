package com.nuvio.app.features.player

import androidx.compose.ui.Modifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlayerSubtitleLanguageSwitchTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun cleanup() {
        scope.cancel()
    }

    @Test
    fun targetIsTheOwnLanguageUnlessItIsShownThenTheSpokenOne() {
        // Device language en-US with Spanish as the secondary preference.
        val own = listOf("en-us", "en", "es")
        assertEquals(own, subtitleSwitchTargetLanguages(shownLanguage = "ger", spokenLanguage = "de", ownLanguages = own))
        assertEquals(own, subtitleSwitchTargetLanguages(shownLanguage = null, spokenLanguage = "de", ownLanguages = own))
        assertEquals(listOf("de"), subtitleSwitchTargetLanguages(shownLanguage = "eng", spokenLanguage = "de", ownLanguages = own))
        assertEquals(listOf("de"), subtitleSwitchTargetLanguages(shownLanguage = "spa", spokenLanguage = "de", ownLanguages = own))
        // An English film with English subtitles has nothing to switch to.
        assertEquals(emptyList(), subtitleSwitchTargetLanguages(shownLanguage = "eng", spokenLanguage = "en", ownLanguages = own))
        // Without own languages the spoken one is the only target.
        assertEquals(listOf("de"), subtitleSwitchTargetLanguages(shownLanguage = null, spokenLanguage = "de", ownLanguages = emptyList()))
        assertEquals(emptyList(), subtitleSwitchTargetLanguages(shownLanguage = "de", spokenLanguage = "de", ownLanguages = emptyList()))
    }

    @Test
    fun syncedSubtitlesComeFirst() {
        val tracks = listOf(
            SubtitleTrack(index = 0, id = "3", label = "English Forced", language = "eng", isForced = true),
            SubtitleTrack(index = 1, id = "4", label = "English", language = "eng"),
        )
        val addons = listOf(
            addon("https://subs.example/en-1.srt", "en"),
            addon("https://subs.example/en-hash.srt", "en", isVideoHashMatch = true),
        )

        assertEquals(SubtitleChoice.BuiltIn(1), findSubtitleForLanguageSwitch(tracks, addons, "en"))
        assertEquals(
            SubtitleChoice.Addon("https://subs.example/en-hash.srt"),
            findSubtitleForLanguageSwitch(tracks.take(1), addons, "en"),
        )
        assertEquals(
            SubtitleChoice.Addon("https://subs.example/en-1.srt"),
            findSubtitleForLanguageSwitch(emptyList(), addons.take(1), "en"),
        )
        assertNull(findSubtitleForLanguageSwitch(tracks, addons, "fr"))
    }

    @Test
    fun switchShowsTheOwnLanguageAndTheNextSwitchReturnsToTheSubtitleBefore() {
        val controller = RecordingController(
            subtitleTracks = listOf(SubtitleTrack(index = 0, id = "3", label = "English", language = "eng")),
        )
        val german = addon("https://subs.example/de.srt", "de")
        val runtime = runtime(controller).apply {
            addonSubtitles = listOf(german, addon("https://subs.example/en.srt", "en"))
            refreshTracks()
            // The user picked the German addon subtitle and moved it by 300 ms.
            selectedAddonSubtitleId = german.selectionKey
            useCustomSubtitles = true
            applyStartingSubtitleDelayMs(300)
        }
        controller.calls.clear()

        runtime.switchSubtitleLanguage()

        assertEquals(listOf("select 0"), controller.calls)
        assertEquals(0, runtime.selectedSubtitleIndex)
        assertNull(runtime.selectedAddonSubtitleId)
        assertEquals(0, runtime.subtitleDelayMs)
        assertNotified(runtime, "English · Built-in")
        assertTrue(runtime.isUserExplicitSubtitleSelection)

        runtime.switchSubtitleLanguage()

        assertEquals(listOf("select 0", "uri https://subs.example/de.srt"), controller.calls)
        assertEquals(german.selectionKey, runtime.selectedAddonSubtitleId)
        assertEquals(300, runtime.subtitleDelayMs)
        assertNotified(runtime, "German · Test")
    }

    @Test
    fun fromEnglishAnAddonSubtitleInTheSpokenLanguageIsLoaded() {
        // The user's release: German only as a forced built-in track, full German from the addon.
        val controller = RecordingController(
            subtitleTracks = listOf(
                SubtitleTrack(index = 0, id = "1", label = "Forced", language = "ger", isForced = true),
                SubtitleTrack(index = 1, id = "2", label = "English", language = "eng"),
            ),
        )
        val runtime = runtime(controller).apply {
            addonSubtitles = listOf(addon("https://subs.example/de.srt", "ger"))
            refreshTracks()
            selectedSubtitleIndex = 1
        }
        controller.calls.clear()

        runtime.switchSubtitleLanguage()

        assertEquals(listOf("uri https://subs.example/de.srt"), controller.calls)
        assertEquals("https://subs.example/de.srt", runtime.selectedAddonSubtitleId)
        // The spoken language is what the user watches with: AutoSync may save it.
        assertFalse(runtime.isLanguageSwitchPeek("https://subs.example/de.srt"))
        assertNotified(runtime, "German · Test")
    }

    @Test
    fun anOwnLanguageAddonSubtitleIsAQuickLook() {
        val controller = RecordingController(
            subtitleTracks = listOf(SubtitleTrack(index = 0, id = "1", label = "Deutsch", language = "ger")),
        )
        val runtime = runtime(controller).apply {
            addonSubtitles = listOf(addon("https://subs.example/en.srt", "en"))
            refreshTracks()
            selectedSubtitleIndex = 0
        }

        runtime.switchSubtitleLanguage()

        assertEquals("https://subs.example/en.srt", runtime.selectedAddonSubtitleId)
        assertTrue(runtime.isLanguageSwitchPeek("https://subs.example/en.srt"))
        runtime.switchSubtitleLanguage()
        assertEquals(0, runtime.selectedSubtitleIndex)
        assertFalse(runtime.isLanguageSwitchPeek("https://subs.example/en.srt"))
    }

    @Test
    fun aForcedSubtitleIsNeverReturnedTo() {
        // The user's case: the remembered pick was the forced German track.
        val controller = RecordingController(
            subtitleTracks = listOf(
                SubtitleTrack(index = 0, id = "1", label = "Forced", language = "ger", isForced = true),
                SubtitleTrack(index = 1, id = "2", label = "English", language = "eng"),
            ),
        )
        val runtime = runtime(controller).apply {
            addonSubtitles = listOf(addon("https://subs.example/de-forced.srt", "ger").copy(id = "forced-de"), addon("https://subs.example/de.srt", "ger"))
            refreshTracks()
            selectedSubtitleIndex = 0
        }
        controller.calls.clear()

        runtime.switchSubtitleLanguage()
        assertEquals(1, runtime.selectedSubtitleIndex)
        runtime.switchSubtitleLanguage()

        assertEquals(listOf("select 1", "uri https://subs.example/de.srt"), controller.calls)
        assertEquals("https://subs.example/de.srt", runtime.selectedAddonSubtitleId)
    }

    @Test
    fun aPickInBetweenStartsANewSwitch() {
        val controller = RecordingController(
            subtitleTracks = listOf(
                SubtitleTrack(index = 0, id = "3", label = "English", language = "eng"),
                SubtitleTrack(index = 1, id = "4", label = "Deutsch", language = "ger"),
            ),
        )
        val runtime = runtime(controller).apply {
            refreshTracks()
            selectedSubtitleIndex = 1
        }

        runtime.switchSubtitleLanguage()
        assertEquals(0, runtime.selectedSubtitleIndex)
        // The user turns the subtitles off in the panel: the switch no longer leads back to German.
        runtime.selectedSubtitleIndex = -1
        runtime.syncSubtitleTrackSelection(-1)
        runtime.switchSubtitleLanguage()

        assertEquals(0, runtime.selectedSubtitleIndex)
    }

    @Test
    fun noSubtitleInTheTargetLanguageKeepsTheShownOne() {
        val controller = RecordingController(
            subtitleTracks = listOf(SubtitleTrack(index = 0, id = "4", label = "Deutsch", language = "ger")),
        )
        val runtime = runtime(controller).apply {
            refreshTracks()
            selectedSubtitleIndex = 0
        }
        val callsBefore = controller.calls.size

        runtime.switchSubtitleLanguage()

        assertEquals(callsBefore, controller.calls.size)
        assertEquals(0, runtime.selectedSubtitleIndex)
        assertNotified(runtime, "No English subtitles")
    }

    /** The message is built with suspending resource lookups, so it may land a moment later. */
    private fun assertNotified(runtime: PlayerScreenRuntime, message: String) {
        val deadline = System.currentTimeMillis() + 5_000
        while (runtime.playerNotificationMessage != message && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(message, runtime.playerNotificationMessage)
    }

    private fun addon(url: String, language: String, isVideoHashMatch: Boolean = false) = AddonSubtitle(
        id = url,
        url = url,
        language = language,
        display = language,
        addonName = "Test",
        isVideoHashMatch = isVideoHashMatch,
    )

    private fun runtime(controller: RecordingController) = PlayerScreenRuntime(
        PlayerScreenArgs(
            profileId = 1,
            title = "Series",
            sourceUrl = "https://example.com/episode-1.mkv",
            sourceAudioUrl = null,
            sourceHeaders = emptyMap(),
            sourceResponseHeaders = emptyMap(),
            streamType = null,
            providerName = "Test",
            streamTitle = "Episode 1",
            streamSubtitle = null,
            initialBingeGroup = null,
            pauseDescription = null,
            onBack = {},
            onOpenInExternalPlayer = null,
            onOpenExternalUrl = null,
            modifier = Modifier,
            logo = null,
            poster = null,
            background = null,
            seasonNumber = 1,
            episodeNumber = 1,
            episodeTitle = "Episode 1",
            episodeThumbnail = null,
            contentType = "series",
            videoId = "tt2026:1:1",
            // Blank so no stored track preference is read or written.
            parentMetaId = "",
            parentMetaType = "series",
            providerAddonId = "test",
            torrentInfoHash = null,
            torrentFileIdx = null,
            torrentFilename = null,
            torrentTrackers = emptyList(),
            initialPositionMs = 0L,
            initialProgressFraction = null,
        ),
    ).apply {
        scope = this@PlayerSubtitleLanguageSwitchTest.scope
        // Subtitles stay off on their own; English is the user's language, German is spoken.
        playerSettingsUiState = PlayerSettingsUiState(
            preferredSubtitleLanguage = SubtitleLanguageOption.NONE,
            secondaryPreferredSubtitleLanguage = "en-US",
        )
        playbackSnapshot = PlayerPlaybackSnapshot(isLoading = false)
        playerController = controller
    }

    private class RecordingController(
        private var subtitleTracks: List<SubtitleTrack>,
    ) : PlayerEngineController {
        val calls = mutableListOf<String>()

        override fun selectSubtitleTrack(index: Int) {
            calls += "select $index"
            subtitleTracks = subtitleTracks.map { it.copy(isSelected = it.index == index) }
        }

        override fun clearExternalSubtitleAndSelect(trackIndex: Int) = selectSubtitleTrack(trackIndex)
        override fun setSubtitleUri(url: String) {
            calls += "uri $url"
        }

        override fun getAudioTracks() = listOf(AudioTrack(index = 0, id = "1", label = "Deutsch", language = "ger", isSelected = true))
        override fun getSubtitleTracks() = subtitleTracks
        override fun play() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun seekBy(offsetMs: Long) = Unit
        override fun retry() = Unit
        override fun setPlaybackSpeed(speed: Float) = Unit
        override fun applyAudioLanguagePreferences(languages: List<String>) = Unit
        override fun selectAudioTrack(index: Int) = Unit
        override fun clearExternalSubtitle() = Unit
    }
}
