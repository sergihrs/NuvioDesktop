package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DownloadLanguageSummaryTest {
    @Test
    fun namesOwnLanguagesAndCountsTheRestByLanguage() {
        val subtitles = listOf("en", "es", "en-us", "bg-bg", "es-419", "es-es", "de", "de-de", "pt-br", "pt")

        assertEquals("EN, ES +3", subtitles.languageSummary(own = setOf("en", "es")))
    }

    @Test
    fun withoutOwnLanguagesNamesTheFirstThree() {
        assertEquals("FR, DE, IT +2", listOf("fr", "de", "it", "ja", "ko").languageSummary(own = setOf("en")))
        assertEquals("FR, DE", listOf("fr", "de-de").languageSummary(own = emptySet()))
    }

    @Test
    fun noLanguagesNoText() {
        assertNull(emptyList<String>().languageSummary(own = setOf("en")))
    }
}
