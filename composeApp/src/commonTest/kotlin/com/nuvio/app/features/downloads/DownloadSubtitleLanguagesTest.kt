package com.nuvio.app.features.downloads

import com.nuvio.app.features.streams.StreamSubtitle
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DownloadSubtitleLanguagesTest {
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
    fun eachLanguageSavesItsBestTwoFullSubtitlesAndOneForced() {
        val english = listOf("en-1", "en-2", "en-3").map { savable("eng", it) }
        val englishForced = listOf("en-forced-1", "en-forced-2").map { savable("eng", it, isForced = true) }
        val french = savable("fre", "fr")
        val german = savable("ger", "de")
        val available = english + englishForced + listOf(french, german, savable("ger", "de-forced", isForced = true))

        assertEquals(
            listOf(
                SubtitleChoice("en", 2, english),
                SubtitleChoice("en", 1, englishForced),
                SubtitleChoice("fr", 2, listOf(french)),
            ),
            subtitlesToSave(available, languages = listOf("en", "fr"), saved = emptyList()),
        )
    }

    @Test
    fun subtitlesSavedBeforeCountTowardTheirLanguage() {
        val english = listOf("en-1", "en-2", "en-3").map { savable("en", it) }

        assertEquals(
            listOf(SubtitleChoice("en", 1, english.drop(1))),
            subtitlesToSave(english, languages = listOf("en"), saved = english.take(1)),
        )
        assertEquals(emptyList<SubtitleChoice>(), subtitlesToSave(english, languages = listOf("en"), saved = english.take(2)))
    }

    @Test
    fun aSubtitleOfTwoMatchingLanguagesIsSavedForTheFirst() {
        val taiwanese = savable("zh-tw", "zh-tw")

        assertEquals(
            listOf(SubtitleChoice("zh", 2, listOf(taiwanese))),
            subtitlesToSave(listOf(taiwanese), languages = listOf("zh", "zh-tw"), saved = emptyList()),
        )
    }

    private fun savable(language: String, name: String, isForced: Boolean = false) =
        SavableSubtitle(StreamSubtitle(url = "https://subs/$name.srt", language = language), isForced)
}
