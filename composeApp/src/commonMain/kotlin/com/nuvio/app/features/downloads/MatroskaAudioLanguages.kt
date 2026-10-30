package com.nuvio.app.features.downloads

import com.nuvio.app.features.player.normalizeLanguageCode

/**
 * Reads the languages of a Matroska (MKV, WebM) file's audio tracks from the start of the file.
 *
 * Muxers write the track list ahead of the first cluster of media, so [HeadBytes] hold it.
 */
internal object MatroskaAudioLanguages {
    const val HeadBytes = 1024 * 1024

    private const val EbmlHeaderId = 0x1A45DFA3L
    private const val SegmentId = 0x18538067L
    private const val TracksId = 0x1654AE6BL
    private const val ClusterId = 0x1F43B675L
    private const val TrackEntryId = 0xAEL
    private const val TrackTypeId = 0x83L
    private const val LanguageId = 0x22B59CL
    private const val LanguageBcp47Id = 0x22B59DL
    private const val AudioTrackType = 2L

    // The Matroska default when a track names no language.
    private const val DefaultLanguage = "eng"

    /**
     * The normalized languages of the audio tracks in file order, without repeats and unknown languages, or null
     * when [head] is not the start of a Matroska file or its track list lies beyond it.
     */
    fun read(head: ByteArray): List<String>? {
        val ebmlHeader = head.elementAt(0)?.takeIf { it.id == EbmlHeaderId } ?: return null
        val segment = head.elementAt(ebmlHeader.end ?: return null)?.takeIf { it.id == SegmentId } ?: return null
        var offset = segment.dataStart
        while (true) {
            val element = head.elementAt(offset) ?: return null
            when (element.id) {
                TracksId -> return head.audioLanguages(element)
                ClusterId -> return null
            }
            offset = element.end ?: return null
        }
    }

    private fun ByteArray.audioLanguages(tracks: Element): List<String>? {
        val tracksEnd = tracks.end?.takeIf { it <= size } ?: return null
        return children(tracks.dataStart, tracksEnd)
            .filter { it.id == TrackEntryId }
            .mapNotNull { entry ->
                val fields = children(entry.start, entry.end)
                val trackType = fields.firstOrNull { it.id == TrackTypeId }?.let { unsigned(it) }
                if (trackType != AudioTrackType) return@mapNotNull null
                val language = fields.firstOrNull { it.id == LanguageBcp47Id }?.let { text(it) }
                    ?: fields.firstOrNull { it.id == LanguageId }?.let { text(it) }
                    ?: DefaultLanguage
                normalizeLanguageCode(language)?.takeUnless { it == "und" }
            }
            .distinct()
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

    private fun ByteArray.unsigned(span: Span): Long =
        (span.start until span.end).fold(0L) { value, index -> (value shl 8) or (this[index].toLong() and 0xFF) }

    private fun ByteArray.text(span: Span): String? =
        decodeToString(span.start, span.end).trimEnd('\u0000').trim().takeIf { it.isNotEmpty() }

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
