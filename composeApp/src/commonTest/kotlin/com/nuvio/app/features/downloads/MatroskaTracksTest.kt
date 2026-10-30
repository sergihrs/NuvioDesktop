package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MatroskaTracksTest {
    @Test
    fun audioTrackLanguagesAreReadInFileOrder() {
        val file = matroska(
            tracks(
                track(type = 1),
                track(type = 2, language = "ita"),
                track(type = 2, language = "eng"),
                track(type = 2, language = "ger"),
                track(type = 17, language = "fre"),
            ),
        )

        assertEquals(listOf("it", "en", "de"), MatroskaTracks.read(file)?.audio)
    }

    @Test
    fun theBcp47TagWinsAndAMissingLanguageMeansEnglish() {
        val file = matroska(
            tracks(
                track(type = 2, language = "ger", bcp47 = "fr"),
                track(type = 2),
                track(type = 2, language = "und"),
                track(type = 2, language = "eng"),
            ),
        )

        assertEquals(listOf("fr", "en"), MatroskaTracks.read(file)?.audio)
    }

    @Test
    fun forcedAndSignsSubtitlesAreKeptApartFromFullOnes() {
        // The tracks of the S02E06 download: forced ones are flagged, titled "Forced", or both.
        val file = matroska(
            tracks(
                track(type = 2, language = "ita"),
                track(type = 17, language = "ger", name = "Forced"),
                track(type = 17, language = "eng"),
                track(type = 17, language = "eng", name = "SDH"),
                track(type = 17, language = "fre"),
                track(type = 17, language = "ita"),
                track(type = 17, language = "eng", name = "Forced"),
                track(type = 17, language = "ita", name = "Forced", forced = true),
                track(type = 17, language = "spa", forced = true),
                track(type = 17, language = "jpn", name = "Signs & Songs"),
                track(type = 17, language = "por", name = "Full + Songs"),
            ),
        )

        assertEquals(
            DownloadLanguages(
                audio = listOf("it"),
                subtitles = listOf("en", "fr", "it", "pt"),
                forcedSubtitles = listOf("de", "en", "it", "es", "ja"),
            ),
            MatroskaTracks.read(file),
        )
    }

    @Test
    fun aSegmentOfOpenSizeIsReadUpToItsTracks() {
        val file = ebmlHeader() + byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67, 0xFF.toByte()) +
            element(0xEC, ByteArray(4)) + tracks(track(type = 2, language = "jpn"))

        assertEquals(listOf("ja"), MatroskaTracks.read(file)?.audio)
    }

    @Test
    fun tracksAfterTheFirstClusterOrBeyondTheBytesAreUnknown() {
        val cluster = element(0x1F43B675, ByteArray(8))
        val tracks = tracks(track(type = 2, language = "ger"))

        assertNull(MatroskaTracks.read(matroska(cluster, tracks)))
        assertNull(MatroskaTracks.read(matroska(tracks).copyOfRange(0, 60)))
    }

    @Test
    fun otherFilesAreNotMatroska() {
        assertNull(MatroskaTracks.read(byteArrayOf(0, 0, 0, 0x20, 0x66, 0x74, 0x79, 0x70)))
        assertNull(MatroskaTracks.read(ByteArray(0)))
    }

    private fun matroska(vararg children: ByteArray): ByteArray =
        ebmlHeader() + element(0x18538067, *children)

    private fun ebmlHeader(): ByteArray = element(0x1A45DFA3, element(0x4282, "matroska".encodeToByteArray()))

    private fun tracks(vararg entries: ByteArray): ByteArray = element(0x1654AE6B, *entries)

    private fun track(
        type: Int,
        language: String? = null,
        bcp47: String? = null,
        name: String? = null,
        forced: Boolean = false,
    ): ByteArray =
        element(
            0xAE,
            element(0x83, byteArrayOf(type.toByte())),
            name?.let { element(0x536E, it.encodeToByteArray()) } ?: ByteArray(0),
            language?.let { element(0x22B59C, it.encodeToByteArray()) } ?: ByteArray(0),
            bcp47?.let { element(0x22B59D, it.encodeToByteArray()) } ?: ByteArray(0),
            if (forced) element(0x55AA, byteArrayOf(1)) else ByteArray(0),
        )

    /** An element with its ID bytes as written and an 8-byte size. */
    private fun element(id: Long, vararg payload: ByteArray): ByteArray {
        val data = payload.fold(ByteArray(0)) { all, part -> all + part }
        val idBytes = generateSequence(id) { it shr 8 }.takeWhile { it > 0 }
            .map { (it and 0xFF).toByte() }.toList().reversed().toByteArray()
        val size = ByteArray(8) { index -> (data.size.toLong() shr (8 * (7 - index))).toByte() }
        size[0] = 0x01
        return idBytes + size + data
    }
}
