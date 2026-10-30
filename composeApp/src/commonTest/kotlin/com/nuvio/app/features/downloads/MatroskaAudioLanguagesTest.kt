package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MatroskaAudioLanguagesTest {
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

        assertEquals(listOf("it", "en", "de"), MatroskaAudioLanguages.read(file))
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

        assertEquals(listOf("fr", "en"), MatroskaAudioLanguages.read(file))
    }

    @Test
    fun aSegmentOfOpenSizeIsReadUpToItsTracks() {
        val file = ebmlHeader() + byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67, 0xFF.toByte()) +
            element(0xEC, ByteArray(4)) + tracks(track(type = 2, language = "jpn"))

        assertEquals(listOf("ja"), MatroskaAudioLanguages.read(file))
    }

    @Test
    fun tracksAfterTheFirstClusterOrBeyondTheBytesAreUnknown() {
        val cluster = element(0x1F43B675, ByteArray(8))
        val tracks = tracks(track(type = 2, language = "ger"))

        assertNull(MatroskaAudioLanguages.read(matroska(cluster, tracks)))
        assertNull(MatroskaAudioLanguages.read(matroska(tracks).copyOfRange(0, 60)))
    }

    @Test
    fun otherFilesAreNotMatroska() {
        assertNull(MatroskaAudioLanguages.read(byteArrayOf(0, 0, 0, 0x20, 0x66, 0x74, 0x79, 0x70)))
        assertNull(MatroskaAudioLanguages.read(ByteArray(0)))
    }

    private fun matroska(vararg children: ByteArray): ByteArray =
        ebmlHeader() + element(0x18538067, *children)

    private fun ebmlHeader(): ByteArray = element(0x1A45DFA3, element(0x4282, "matroska".encodeToByteArray()))

    private fun tracks(vararg entries: ByteArray): ByteArray = element(0x1654AE6B, *entries)

    private fun track(type: Int, language: String? = null, bcp47: String? = null): ByteArray =
        element(
            0xAE,
            element(0x83, byteArrayOf(type.toByte())),
            language?.let { element(0x22B59C, it.encodeToByteArray()) } ?: ByteArray(0),
            bcp47?.let { element(0x22B59D, it.encodeToByteArray()) } ?: ByteArray(0),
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
