package com.nuvio.app.features.downloads

internal data class DownloadPlatformRequest(
    val item: DownloadItem,
) {
    val sourceUrl: String get() = item.sourceUrl
    val sourceHeaders: Map<String, String> get() = item.sourceHeaders
    val destinationFileName: String get() = item.fileName
}

internal interface DownloadsTaskHandle {
    fun cancel()
}

internal expect object DownloadsPlatformDownloader {
    val supportsTorrentSources: Boolean

    fun start(
        request: DownloadPlatformRequest,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
        onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
        onFailure: (message: String) -> Unit,
        onPaused: () -> Unit,
    ): DownloadsTaskHandle

    fun restoreItem(item: DownloadItem): DownloadItem

    fun removeFile(localFileUri: String?): Boolean

    /**
     * Removes what [item]'s transfer keeps besides a finished file: the partial file, subtitles and, unless
     * [keepTorrentState] as another download shares its torrent, the torrent's resume state. A task of it that was
     * just cancelled may still be stopping; nothing of it is left once it has.
     */
    fun removePartialFile(item: DownloadItem, keepTorrentState: Boolean)

    fun resolveLocalFileUri(localFileUri: String?, destinationFileName: String): String?

    /** Up to [maxBytes] from the start of a downloaded file, or null when it can't be read. */
    fun readFileStart(localFileUri: String, maxBytes: Int): ByteArray?

    fun openDownloadsDirectory(): Boolean
}
