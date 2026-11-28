package com.nuvio.app.features.p2p

import com.nuvio.engine.NuvioEngine
import com.nuvio.engine.NuvioStream

/**
 * Prepares the stream of the file a link lists: [fileIndex], or the file named [filename] when the link gives no index
 * or its index holds another name. Given a name, the engine streams the first file of that name, even when the index
 * points at another file of the same name: "[Anime Time] One Piece (0001-1071+Movies+Specials)" holds episode 1 in
 * three folders, and Torrentio's index of the 1080p one (438) played the 480p copy (26).
 */
internal suspend fun NuvioEngine.prepareListedFile(torrentId: String, fileIndex: Int?, filename: String?): NuvioStream {
    val stream = prepareStream(torrentId, fileIndex, filename)
    if (fileIndex == null || stream.fileIndex == fileIndex) return stream
    val indexedPath = files(torrentId).firstOrNull { it.index == fileIndex }?.path
    if (!nameHintPassedOverIndex(filename, indexedPath)) return stream
    stopStream(stream.id)
    return prepareStream(torrentId, fileIndex, null)
}

/** Whether the file at the listed index, at [indexedPath], is named [filename], so a stream of another file missed it. */
internal fun nameHintPassedOverIndex(filename: String?, indexedPath: String?): Boolean =
    filename != null && indexedPath?.substringAfterLast('/') == filename
