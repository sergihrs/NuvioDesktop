package com.nuvio.app.features.downloads

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamSubtitle
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadSubtitleLanguagesDialogTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun theTickedLanguagesAreDownloaded() {
        var downloaded: List<String>? = null
        compose.setContent {
            DownloadSubtitleLanguagesDialog(
                contentType = "movie",
                videoId = "tt1",
                parentMetaType = "movie",
                parentMetaId = "tt1",
                stream = StreamItem(
                    name = "Stream",
                    addonName = "Test",
                    addonId = "test",
                    externalSubtitles = listOf(
                        StreamSubtitle("https://subs.example/en.srt", "eng"),
                        StreamSubtitle("https://subs.example/fr.srt", "fre"),
                    ),
                ),
                onDownload = { downloaded = it },
                onDismiss = {},
            )
        }

        compose.waitUntil { compose.onAllNodesWithText("French").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("French").performClick()
        compose.onNodeWithText("Download file").performClick()

        compose.runOnIdle { assertEquals(listOf("fr"), downloaded) }
    }
}
