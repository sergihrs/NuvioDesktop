package com.nuvio.app.features.downloads

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.details.components.SeasonWatchedActionSheet
import com.nuvio.app.features.streams.AddonStreamGroup
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamParser
import kotlinx.coroutines.CoroutineScope
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.assertEquals

/**
 * The season download dialog on real addon answers for a ten-episode season, fetched through a fake: episode 2 is
 * downloaded already and an eleventh episode has not aired.
 */
@OptIn(ExperimentalTestApi::class)
class SeasonDownloadDialogTest {
    @get:Rule
    val compose = createComposeRule()

    private val downloads = mutableListOf<DownloadRequest>()
    private var dismissed = false

    @Before
    fun requireIsolatedStorage() {
        // The stream cards read the badge and debrid settings; never from the real user data.
        assumeTrue(
            "DesktopStorage is not isolated in a temporary directory",
            DesktopStorage.rootDir.toAbsolutePath().normalize().startsWith(temporaryRoot),
        )
    }

    @Test
    fun pickingAStreamShowsThePlanAndConfirmingDownloadsIt() {
        compose.setContent {
            NuvioTheme(darkTheme = true) {
                SeasonDownloadDialog(state = rememberState(), onDismiss = { dismissed = true })
            }
        }

        // Every episode's streams are in: the season pack covers all nine episodes to download.
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodesWithTextCount("Whole season") > 0
        }
        compose.onNodeWithText("Sources for S2 E1").assertExists()

        clickStream(FluxReleaseE1)
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodesWithTextCount(PlanCounts) > 0
        }

        // Episode 5 has no matching source: pick one of its own.
        compose.onNode(hasText("S2 E5", substring = true)).performClick()
        compose.onNodeWithText("Pick a source for S2 E5").assertExists()
        clickStream(FluxRelease1080pE5)
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodesWithTextCount("9 will download · 2 from a similar release · 1 already downloaded · 1 not aired") > 0
        }

        compose.onNodeWithText("Download 9 episodes").performClick()
        compose.waitForIdle()

        assertEquals(true, dismissed)
        assertEquals(listOf(1, 3, 4, 5, 6, 7, 8, 9, 10), downloads.map { it.target.episodeNumber })
        assertEquals("tt-show:2:5", downloads.single { it.target.episodeNumber == 5 }.target.videoId)
        assertEquals("f92bbf", downloads.single { it.target.episodeNumber == 5 }.stream.infoHash?.take(6))
        assertEquals("7904ff", downloads.first().stream.infoHash?.take(6))
    }

    /** Renders the source picker with its coverage badges and the summary, for a look at them. */
    @Test
    fun renderPickerAndSummary() {
        var state: SeasonDownloadState? = null
        val scene = ImageComposeScene(width = 1100, height = 980, density = Density(1.5f)) {
            NuvioTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.nuvio.colors.background)) {
                    val current = rememberState()
                    state = current
                    SeasonDownloadDialog(state = current, onDismiss = {})
                }
            }
        }
        val directory = File("build/reports/season-download").apply { mkdirs() }
        try {
            fun renderUntil(done: () -> Boolean) {
                var frame = 0L
                while (!done() && frame < 600) {
                    scene.render(frame * 16_000_000L)
                    Thread.sleep(10)
                    frame += 1
                }
                repeat(30) { scene.render((frame + it) * 16_000_000L) }
            }

            renderUntil { state?.coverage != null }
            File(directory, "01_picker.png").writeBytes(scene.render().encodeToData()!!.bytes)

            val current = state!!
            current.select(current.firstEpisodeStreams().single { it.infoHash!!.startsWith("7904ff") })
            renderUntil { current.plan != null }
            File(directory, "02_summary.png").writeBytes(scene.render().encodeToData()!!.bytes)
        } finally {
            scene.close()
        }
    }

    private fun clickStream(text: String) {
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(text, substring = true))
        compose.onNodeWithText(text, substring = true).performClick()
    }

    /** Renders the season sheet with its download row. */
    @Test
    fun renderSeasonSheetEntry() {
        val scene = ImageComposeScene(width = 900, height = 700, density = Density(1.5f)) {
            NuvioTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.nuvio.colors.background)) {
                    SeasonWatchedActionSheet(
                        seasonLabel = "Season 2",
                        isSeasonWatched = false,
                        canMarkPreviousSeasons = true,
                        onDismiss = {},
                        onToggleSeasonWatched = {},
                        onMarkPreviousSeasonsWatched = {},
                        downloadableEpisodeCount = 9,
                        onDownloadSeason = {},
                    )
                }
            }
        }
        try {
            repeat(60) { frame -> scene.render(frame * 16_000_000L) }
            val directory = File("build/reports/season-download").apply { mkdirs() }
            File(directory, "00_season_sheet.png").writeBytes(scene.render(60 * 16_000_000L).encodeToData()!!.bytes)
        } finally {
            scene.close()
        }
    }

    @Composable
    private fun rememberState(): SeasonDownloadState {
        val scope = rememberCoroutineScope()
        return remember { state(scope) }
    }

    private fun state(scope: CoroutineScope) = SeasonDownloadState(
        episodes = (1..11).map { episode ->
            DownloadableEpisode(
                episode = SeasonEpisode(
                    season = 2,
                    episode = episode,
                    isReleased = episode <= 10,
                    isDownloaded = episode == 2,
                ),
                target = DownloadTarget(
                    contentType = "series",
                    videoId = "tt-show:2:$episode",
                    parentMetaId = "tt-show",
                    parentMetaType = "series",
                    title = "Show",
                    logo = null,
                    poster = null,
                    background = null,
                    seasonNumber = 2,
                    episodeNumber = episode,
                    episodeTitle = "Episode $episode",
                ),
            )
        },
        singleEpisode = false,
        scope = scope,
        fetchStreams = { target ->
            listOf(AddonStreamGroup("Torrentio", "addon:torrentio", fixture(target.episodeNumber!!)))
        },
        isDownloadable = { true },
        onDownload = { downloads += it },
    )

    private fun SeasonDownloadState.firstEpisodeStreams(): List<StreamItem> =
        (sources.getValue(1) as EpisodeSources.Loaded).streams

    private fun ComposeContentTestRule.onAllNodesWithTextCount(text: String): Int =
        onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().size

    private fun fixture(episode: Int): List<StreamItem> =
        javaClass.getResource("/season-download/severance-s2e%02d.json".format(episode))
            ?.readText()
            ?.let { StreamParser.parse(payload = it, addonName = "Torrentio", addonId = "addon:torrentio") }
            .orEmpty()

    companion object {
        private const val FluxReleaseE1 = "Severance S02E01 Hello Ms Cobel 2160p ATVP WEB-DL DDP5 1 Atmos DV HDR H 265-FLUX"
        private const val FluxRelease1080pE5 = "Severance S02E05 Trojans Horse 1080p ATVP WEB-DL DDP5 1 Atmos H 264-FLUX"
        private const val PlanCounts =
            "8 will download · 2 from a similar release · 1 already downloaded · 1 not aired · 1 needs a pick"

        private val temporaryRoot = Paths.get(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize()

        @BeforeClass
        @JvmStatic
        fun isolateUserHome() {
            // Used by DesktopStorage when no XDG_CONFIG_HOME/XDG_CACHE_HOME override is present.
            System.setProperty("user.home", Files.createTempDirectory("nuvio-season-download-test").toString())
        }
    }
}
