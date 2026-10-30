package com.nuvio.app.features.downloads

import com.nuvio.app.features.streams.StreamSubtitle
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DownloadSubtitleLanguagesTest {
    @Test
    fun addonLanguageCodesAreOfferedOncePerLanguage() {
        val subtitles = listOf("eng", "en", "fre", "", "pt-BR").map { savable(it) }

        assertEquals(listOf("en", "fr", "pt-br"), downloadSubtitleLanguageOptions(subtitles))
    }

    @Test
    fun languagesWithOnlyForcedSubtitlesAreNotOffered() {
        val subtitles = listOf(savable("ger", isForced = true), savable("eng", isForced = true), savable("eng"))

        assertEquals(listOf("en"), downloadSubtitleLanguageOptions(subtitles))
    }

    @Test
    fun savedSubtitlesComeFirstAndNoLanguageRepeats() {
        val saved = DownloadLanguages(subtitles = listOf("en", "de"), forcedSubtitles = listOf("de"))
        val file = DownloadLanguages(
            audio = listOf("it", "en", "de"),
            subtitles = listOf("en", "fr", "it"),
            forcedSubtitles = listOf("de", "en", "it"),
        )

        assertEquals(
            DownloadLanguages(
                audio = listOf("it", "en", "de"),
                subtitles = listOf("en", "de", "fr", "it"),
                forcedSubtitles = listOf("de", "en", "it"),
            ),
            saved + file,
        )
    }

    @Test
    fun downloadsDescribedBeforeSubtitleTracksWereReadAreReadAgain() {
        val item = Json { ignoreUnknownKeys = true }.decodeFromString<DownloadItem>(
            """{"id":"1","contentType":"movie","parentMetaId":"tt1","parentMetaType":"movie","videoId":"tt1",""" +
                """"title":"Movie","streamTitle":"Movie","providerName":"Test","sourceUrl":"https://video",""" +
                """"audioLanguages":["it"],"savedSubtitleLanguages":["en"],""" +
                """"fileName":"movie.mkv","status":"Completed","createdAtEpochMs":0,"updatedAtEpochMs":0}""",
        )

        assertNull(item.languages)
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

    private fun savable(language: String, isForced: Boolean = false) =
        SavableSubtitle(StreamSubtitle(url = "https://subs/$language/$isForced", language = language), isForced)
}
