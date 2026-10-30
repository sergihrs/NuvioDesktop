package com.nuvio.app.features.downloads

import com.nuvio.app.features.player.SubtitleTrack
import com.nuvio.app.features.player.inferForcedSubtitleTrack
import com.nuvio.app.features.player.isFullSubtitleTrack
import com.nuvio.app.features.player.normalizeLanguageCode

/**
 * Reads the languages of a Matroska (MKV, WebM) file's audio and subtitle tracks from the start of the file.
 *
 * Muxers write the track list ahead of the first cluster of media, so [HeadBytes] hold it.
 */
internal object MatroskaTracks {
    const val HeadBytes = 1024 * 1024

    private const val EbmlHeaderId = 0x1A45DFA3L
    private const val SegmentId = 0x18538067L
    private const val TracksId = 0x1654AE6BL
    private const val ClusterId = 0x1F43B675L
    private const val TrackEntryId = 0xAEL
    private const val TrackTypeId = 0x83L
    private const val NameId = 0x536EL
    private const val LanguageId = 0x22B59CL
    private const val LanguageBcp47Id = 0x22B59DL
    private const val FlagForcedId = 0x55AAL
    private const val AudioTrackType = 2L
    private const val SubtitleTrackType = 0x11L

    // The Matroska default when a track names no language.
    private const val DefaultLanguage = "eng"

    /**
     * The normalized languages of the audio tracks and of the full and the forced (or signs) subtitle tracks, in
     * file order without repeats and unknown languages, or null when [head] is not the start of a Matroska file or
     * its track list lies beyond it.
     */
    fun read(head: ByteArray): DownloadLanguages? {
        val ebmlHeader = head.elementAt(0)?.takeIf { it.id == EbmlHeaderId } ?: return null
        val segment = head.elementAt(ebmlHeader.end ?: return null)?.takeIf { it.id == SegmentId } ?: return null
        var offset = segment.dataStart
        while (true) {
            val element = head.elementAt(offset) ?: return null
            when (element.id) {
                TracksId -> return head.trackLanguages(element)
                ClusterId -> return null
            }
            offset = element.end ?: return null
        }
    }

    private fun ByteArray.trackLanguages(tracks: Element): DownloadLanguages? {
        val tracksEnd = tracks.end?.takeIf { it <= size } ?: return null
        val entries = children(tracks.dataStart, tracksEnd)
            .filter { it.id == TrackEntryId }
            .map { entry -> children(entry.start, entry.end) }
        // Judged like the player judges the file's tracks, so the row and the player agree on what is forced.
        val subtitles = entries.filter { unsigned(it, TrackTypeId) == SubtitleTrackType }.mapIndexed { index, fields ->
            val name = text(fields, NameId)
            val language = language(fields)
            SubtitleTrack(
                index = index,
                id = index.toString(),
                label = name.orEmpty(),
                language = language,
                isForced = inferForcedSubtitleTrack(
                    label = name,
                    language = language,
                    trackId = null,
                    hasForcedSelectionFlag = unsigned(fields, FlagForcedId) == 1L,
                ),
            )
        }
        val (full, forced) = subtitles.partition { it.isFullSubtitleTrack() }
        return DownloadLanguages(
            audio = entries.filter { unsigned(it, TrackTypeId) == AudioTrackType }
                .mapNotNull { language(it) }
                .distinct(),
            subtitles = full.mapNotNull { it.language }.distinct(),
            forcedSubtitles = forced.mapNotNull { it.language }.distinct(),
        )
    }

    private fun ByteArray.language(fields: List<Span>): String? {
        val language = text(fields, LanguageBcp47Id) ?: text(fields, LanguageId) ?: DefaultLanguage
        return normalizeLanguageCode(language)?.takeUnless { it == "und" }
    }

    /** The elements from [start] to [end]; empty when one of them is malformed or runs past [end]. */
    private fun ByteArray.children(start: Int, end: Int): List<Span> {
        val spans = mutableListOf<Span>()
        var offset = start
        while (offset < end) {
            val element = elementAt(offset) ?: return emptyList()
            val elementEnd = element.end?.takeIf { it <= end } ?: return emptyList()
            spans += Span(element.id, element.dataStart, elementEnd)
            offset = elementEnd
        }
        return spans
    }

    /** The value of the unsigned integer field [id] among [fields], or null when there is none. */
    private fun ByteArray.unsigned(fields: List<Span>, id: Long): Long? =
        fields.firstOrNull { it.id == id }?.let { span ->
            (span.start until span.end).fold(0L) { value, index -> (value shl 8) or (this[index].toLong() and 0xFF) }
        }

    /** The text of the string field [id] among [fields], or null when there is none or it is blank. */
    private fun ByteArray.text(fields: List<Span>, id: Long): String? =
        fields.firstOrNull { it.id == id }?.let { span ->
            decodeToString(span.start, span.end).trimEnd('\u0000').trim().takeIf { it.isNotEmpty() }
        }

    /** The element whose header starts at [offset], or null when the header doesn't fit in the bytes. */
    private fun ByteArray.elementAt(offset: Int): Element? {
        val id = variableInt(offset, keepMarker = true) ?: return null
        val size = variableInt(offset + id.length, keepMarker = false) ?: return null
        val dataStart = offset + id.length + size.length
        val unknownSize = size.value == (1L shl (7 * size.length)) - 1
        val end = (dataStart + size.value).takeIf { !unknownSize && it <= Int.MAX_VALUE }?.toInt()
        return Element(id = id.value, dataStart = dataStart, end = end)
    }

    private fun ByteArray.variableInt(offset: Int, keepMarker: Boolean): VariableInt? {
        if (offset !in indices) return null
        val first = this[offset].toInt() and 0xFF
        if (first == 0) return null
        val length = first.countLeadingZeroBits() - 24 + 1
        if (offset + length > size) return null
        var value = (if (keepMarker) first else first and (0xFF shr length)).toLong()
        for (index in 1 until length) {
            value = (value shl 8) or (this[offset + index].toLong() and 0xFF)
        }
        return VariableInt(value, length)
    }

    private class VariableInt(val value: Long, val length: Int)

    /** An element's ID and where its data lies; [end] is null when the file left its size open or it is huge. */
    private class Element(val id: Long, val dataStart: Int, val end: Int?)

    /** An element that lies whole within its parent: its ID and data. */
    private class Span(val id: Long, val start: Int, val end: Int)
}
