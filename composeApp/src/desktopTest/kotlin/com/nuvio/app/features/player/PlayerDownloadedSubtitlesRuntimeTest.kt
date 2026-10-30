package com.nuvio.app.features.player

import androidx.compose.ui.Modifier
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.streams.StreamSubtitle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.assertEquals

class PlayerDownloadedSubtitlesRuntimeTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val savedEnglish = StreamSubtitle("file:///downloads/Movie.mkv.subtitles/0.srt", "en", "English")
    private val savedFrench = StreamSubtitle("file:///downloads/Movie.mkv.subtitles/1.vtt", "fr", "French")

    @Before
    fun requireIsolatedStorage() {
        // Subtitle picks are saved through DesktopStorage; never let them touch real user data.
        assumeTrue("DesktopStorage is not isolated in a temporary directory", storageIsIsolated())
        DesktopStorage.wipe()
    }

    @After
    fun cleanup() {
        scope.cancel()
        if (storageIsIsolated()) DesktopStorage.wipe()
    }

    @Test
    fun savedSubtitlesOfADownloadAreListedAndThePreferredOneIsLoaded() {
        val runtime = runtime()
        val controller = runtime.playerController as RecordingController

        runtime.fetchAddonSubtitlesForActiveItem()
        runtime.addonSubtitles = mergeStreamAndAddonSubtitles(
            SubtitleRepository.addonSubtitles.value,
            runtime.externalSubtitles,
        )
        runtime.refreshTracks()

        assertEquals(listOf(savedEnglish.url, savedFrench.url), runtime.visibleAddonSubtitles.map { it.url })
        assertEquals(listOf(savedFrench.url), controller.subtitleUrls)
        assertEquals(savedFrench.url, runtime.selectedAddonSubtitle?.url)
    }

    private fun runtime() = PlayerScreenRuntime(
        PlayerScreenArgs(
            profileId = 1,
            title = "Movie",
            sourceUrl = "file:///downloads/Movie.mkv",
            sourceAudioUrl = null,
            sourceHeaders = emptyMap(),
            sourceResponseHeaders = emptyMap(),
            streamType = null,
            providerName = "Downloaded",
            streamTitle = "Movie",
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
            seasonNumber = null,
            episodeNumber = null,
            episodeTitle = null,
            episodeThumbnail = null,
            contentType = "movie",
            videoId = "tt2026",
            parentMetaId = "tt2026",
            parentMetaType = "movie",
            providerAddonId = null,
            externalSubtitles = listOf(savedEnglish, savedFrench),
            torrentInfoHash = null,
            torrentFileIdx = null,
            torrentFilename = null,
            torrentTrackers = emptyList(),
            initialPositionMs = 0L,
            initialProgressFraction = null,
        ),
    ).apply {
        scope = this@PlayerDownloadedSubtitlesRuntimeTest.scope
        playerSettingsUiState = PlayerSettingsUiState(preferredSubtitleLanguage = "fr")
        playbackSnapshot = PlayerPlaybackSnapshot(isLoading = false)
        playerController = RecordingController()
        resetIdentityStateIfNeeded()
    }

    private class RecordingController : PlayerEngineController {
        val subtitleUrls = mutableListOf<String>()

        override fun setSubtitleUri(url: String) {
            subtitleUrls += url
        }

        override fun getAudioTracks() = emptyList<AudioTrack>()
        override fun getSubtitleTracks() = emptyList<SubtitleTrack>()
        override fun play() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun seekBy(offsetMs: Long) = Unit
        override fun retry() = Unit
        override fun setPlaybackSpeed(speed: Float) = Unit
        override fun applyAudioLanguagePreferences(languages: List<String>) = Unit
        override fun selectAudioTrack(index: Int) = Unit
        override fun selectSubtitleTrack(index: Int) = Unit
        override fun clearExternalSubtitle() = Unit
        override fun clearExternalSubtitleAndSelect(trackIndex: Int) = Unit
    }

    companion object {
        private val temporaryRoot: Path =
            Paths.get(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize()

        @BeforeClass
        @JvmStatic
        fun isolateUserHome() {
            // Used by DesktopStorage when no XDG_CONFIG_HOME/APPDATA override is present.
            System.setProperty("user.home", Files.createTempDirectory("nuvio-downloaded-subtitles-test").toString())
        }

        private fun storageIsIsolated(): Boolean =
            DesktopStorage.rootDir.toAbsolutePath().normalize().startsWith(temporaryRoot)
    }
}
