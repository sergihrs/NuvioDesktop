package com.nuvio.app.features.downloads

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSFileManager
import platform.Foundation.NSURL
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite

@OptIn(ExperimentalForeignApi::class)
internal actual class DownloadArtworkStorage actual constructor(directoryUri: String) {
    private val directory = requireNotNull(NSURL(string = directoryUri).path)

    actual fun write(fileName: String, bytes: ByteArray) {
        check(NSFileManager.defaultManager.createDirectoryAtPath(directory, true, null, null))
        val file = checkNotNull(fopen("$directory/$fileName", "wb"))
        try {
            val written = bytes.usePinned { pinned ->
                fwrite(pinned.addressOf(0), 1.convert(), bytes.size.convert(), file)
            }
            check(written.toLong() == bytes.size.toLong())
        } finally {
            fclose(file)
        }
    }

    actual fun remove() {
        NSFileManager.defaultManager.removeItemAtPath(directory, null)
    }
}
