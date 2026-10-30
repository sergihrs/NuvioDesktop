package com.nuvio.app.features.downloads

import com.nuvio.app.features.addons.httpRequestRaw
import kotlinx.coroutines.CancellationException

/** Copies of a download's artwork, kept next to its video so the download looks right offline. */
internal object DownloadArtwork {
    private const val MaxImageBytes = 16 * 1024 * 1024
    private val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "gif", "svg", "avif")

    /**
     * Copies the item's artwork that has no local copy yet and returns every copy: the file name in the artwork
     * folder by remote URL. Images that can't be fetched now are left out, to be tried again later.
     */
    suspend fun save(item: DownloadItem, localVideoUri: String): Map<String, String> {
        val storage = DownloadArtworkStorage(directoryUri(localVideoUri))
        val saved = item.localArtwork.toMutableMap()
        item.artworkUrls().forEach { (name, url) ->
            if (url in saved) return@forEach
            val bytes = fetch(url) ?: return@forEach
            val fileName = name + url.imageExtension()
            try {
                storage.write(fileName, bytes)
                saved[url] = fileName
            } catch (error: Exception) {
                if (error is CancellationException) throw error
            }
        }
        return saved
    }

    fun isSaved(item: DownloadItem): Boolean = item.artworkUrls().all { (_, url) -> url in item.localArtwork }

    fun fileUri(localVideoUri: String, fileName: String): String = "${directoryUri(localVideoUri)}/$fileName"

    fun remove(localVideoUri: String) {
        DownloadArtworkStorage(directoryUri(localVideoUri)).remove()
    }

    private fun directoryUri(localVideoUri: String): String = "$localVideoUri.artwork"

    /** The item's artwork URLs by the name their copy gets. */
    private fun DownloadItem.artworkUrls(): List<Pair<String, String>> =
        listOf("poster" to poster, "background" to background, "logo" to logo, "still" to episodeThumbnail)
            .mapNotNull { (name, url) -> url?.takeIf { it.isNotBlank() }?.let { name to it } }

    private suspend fun fetch(url: String): ByteArray? =
        try {
            httpRequestRaw(
                method = "GET",
                url = url,
                headers = emptyMap(),
                body = "",
                maxResponseBodyBytes = MaxImageBytes,
            ).takeIf { it.status in 200..299 }
                ?.bodyBytes
                // A body that fills the limit was cut off.
                ?.takeIf { it.isNotEmpty() && it.size < MaxImageBytes }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            null
        }

    private fun String.imageExtension(): String =
        substringBefore('?').substringBefore('#').substringAfterLast('/').substringAfterLast('.', "")
            .lowercase()
            .takeIf { it in imageExtensions }
            ?.let { ".$it" }
            .orEmpty()
}

internal expect class DownloadArtworkStorage(directoryUri: String) {
    fun write(fileName: String, bytes: ByteArray)
    fun remove()
}
