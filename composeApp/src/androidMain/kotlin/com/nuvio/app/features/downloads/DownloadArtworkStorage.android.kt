package com.nuvio.app.features.downloads

import java.io.File
import java.net.URI

internal actual class DownloadArtworkStorage actual constructor(directoryUri: String) {
    private val directory = File(URI(directoryUri))

    actual fun write(fileName: String, bytes: ByteArray) {
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create artwork directory" }
        File(directory, fileName).writeBytes(bytes)
    }

    actual fun remove() {
        directory.deleteRecursively()
    }
}
