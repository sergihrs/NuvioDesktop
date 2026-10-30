package com.nuvio.app.features.downloads

import com.nuvio.app.features.streams.StreamSubtitle
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DownloadSubtitleLanguagesTest {
    @Test
    fun addonLanguageCodesAreOfferedOncePerLanguage() {
        val subtitles = listOf("eng", "en", "fre", "", "pt-BR").map { StreamSubtitle(url = "https://subs/$it", language = it) }

        assertEquals(listOf("en", "fr", "pt-br"), downloadSubtitleLanguageOptions(subtitles))
    }

    @Test
    fun preferredLanguagesAvailableForTheTitleStartTicked() {
        assertEquals(
            setOf("en", "ja"),
            defaultDownloadSubtitleLanguages(
                options = listOf("en", "fr", "ja", "pt-br"),
                preferredLanguages = listOf("en", "de", "ja"),
            ),
        )
    }

    @Test
    fun downloadsSavedBeforeTheLanguageChoiceKeepEveryLanguage() {
        val item = Json.decodeFromString<DownloadItem>(
            """{"id":"1","contentType":"movie","parentMetaId":"tt1","parentMetaType":"movie","videoId":"tt1",""" +
                """"title":"Movie","streamTitle":"Movie","providerName":"Test","sourceUrl":"https://video",""" +
                """"fileName":"movie.mkv","status":"Completed","createdAtEpochMs":0,"updatedAtEpochMs":0}""",
        )

        assertNull(item.subtitleLanguages)
    }
}
