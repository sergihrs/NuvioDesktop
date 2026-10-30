package com.nuvio.app.features.p2p

import co.touchlab.kermit.Logger
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.engine.NuvioEngine
import com.nuvio.engine.NuvioStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// No budget of its own: the engine still keeps 512 MiB of the disk free and evicts below that.
private const val DOWNLOAD_DISK_CACHE_BYTES = Long.MAX_VALUE
private const val PROGRESS_INTERVAL_MS = 1_000L
private const val VERIFICATION_POLL_MS = 500L
private const val VERIFICATION_IDLE_MS = 10_000L

/**
 * Downloads torrent files on an engine instance of its own, so a download runs beside playback without
 * taking over its stream, and never uploads: an engine's upload mode is fixed when it is created.
 *
 * The engine's loopback URL serves blocks before their piece passes the hash check, which suits playback
 * but could leave wrong bytes in a saved file. So the URL is only read to pull the file in; the file is
 * taken from the engine's storage once every piece of it has verified. Downloads run one at a time, and
 * the engine only exists while one runs.
 */
internal object P2pDownloadEngine {
    private val log = Logger.withTag("P2pDownloadEngine")
    private val slot = Mutex()
    private val httpClient: HttpClient = HttpClient.newHttpClient()

    private val stateDirectory = DesktopStorage.rootDir.resolve("nuvio-engine/download-state").toFile()
    private val cacheDirectory = DesktopStorage.cacheDir.resolve("nuvio-engine-downloads").toFile()

    // The torrent being downloaded; [discard] deletes under this lock, so it never pulls files from under the engine.
    private val torrentFilesLock = Any()
    private var runningTorrent: String? = null

    @Volatile
    private var engine: NuvioEngine? = null

    init {
        Runtime.getRuntime().addShutdownHook(
            Thread({ runCatching { engine?.close() } }, "nuvio-download-engine-shutdown"),
        )
    }

    /**
     * Downloads the torrent file to [target] and returns its size. [onProgress] reports verified bytes.
     * An interrupted download keeps the engine's state and pieces, so a resume continues where it was;
     * [discard] drops them.
     */
    suspend fun download(
        request: P2pStreamRequest,
        target: File,
        onProgress: (verifiedBytes: Long, totalBytes: Long?) -> Unit,
    ): Long = slot.withLock {
        val activeEngine = createEngine().also { engine = it }
        var finished = false
        try {
            synchronized(torrentFilesLock) { runningTorrent = canonicalP2pInfoHash(request.infoHash) }
            val magnetUri = buildP2pMagnetUri(
                request.infoHash,
                (P2pStreamingEngine.DEFAULT_TRACKERS + request.trackers).distinct(),
            )
            val torrentId = activeEngine.addMagnet(magnetUri)
            val stream = activeEngine.prepareStream(torrentId, request.fileIdx, request.filename)
            var verifiedBytes = activeEngine.verifiedBytes(stream)
            onProgress(verifiedBytes, stream.fileSize)
            while (verifiedBytes < stream.fileSize) {
                val previousBytes = verifiedBytes
                pullFile(activeEngine, stream, onProgress)
                verifiedBytes = awaitVerification(activeEngine, stream, onProgress)
                if (verifiedBytes == previousBytes) {
                    throw P2pStreamingException("The torrent stopped delivering data")
                }
            }
            val file = activeEngine.files(torrentId).first { it.index == stream.fileIndex }
            check(!file.pathTruncated) { "The torrent file path is too long" }
            activeEngine.removeTorrent(torrentId)
            moveFile(File(cacheDirectory, "payload/$torrentId/${file.path}"), target, stream.fileSize)
            finished = true
            stream.fileSize
        } finally {
            withContext(NonCancellable) {
                if (finished) {
                    reclaimCache(activeEngine)
                }
                engine = null
                try {
                    activeEngine.shutdown()
                } catch (error: Exception) {
                    log.w(error) { "Error shutting down the download engine" }
                }
                synchronized(torrentFilesLock) { runningTorrent = null }
            }
        }
    }

    /**
     * Deletes the resume state and pieces an interrupted download of the torrent left, unless the torrent is being
     * downloaded again.
     */
    fun discard(infoHash: String) {
        val hash = canonicalP2pInfoHash(infoHash)
        synchronized(torrentFilesLock) {
            if (hash == runningTorrent) return
            File(stateDirectory, "nuvio-engine-state/resume/$hash.resume").delete()
            File(cacheDirectory, "payload/$hash").deleteRecursively()
        }
    }

    private fun createEngine(): NuvioEngine {
        P2pSettingsRepository.ensureLoaded()
        check(stateDirectory.mkdirs() || stateDirectory.isDirectory) {
            "Could not create the download engine state directory"
        }
        check(cacheDirectory.mkdirs() || cacheDirectory.isDirectory) {
            "Could not create the download engine cache directory"
        }
        return DesktopEngineLibrary.runtime.create(
            buildNuvioEngineConfig(
                stateDirectory = stateDirectory,
                cacheDirectory = cacheDirectory,
                uploadEnabled = false,
                torrentProfile = P2pSettingsRepository.uiState.value.torrentProfile,
                diskCacheCapacityBytes = DOWNLOAD_DISK_CACHE_BYTES,
            ),
        )
    }

    /** Reads the stream to its end, which makes the engine fetch the pieces in order, as fast as peers allow. */
    private suspend fun pullFile(
        activeEngine: NuvioEngine,
        stream: NuvioStream,
        onProgress: (verifiedBytes: Long, totalBytes: Long?) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val response = httpClient.send(
            HttpRequest.newBuilder(URI(stream.url)).GET().build(),
            HttpResponse.BodyHandlers.ofInputStream(),
        )
        var nextProgressAtMs = 0L
        try {
            response.body().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (input.read(buffer) > 0) {
                    currentCoroutineContext().ensureActive()
                    val now = System.currentTimeMillis()
                    if (now >= nextProgressAtMs) {
                        nextProgressAtMs = now + PROGRESS_INTERVAL_MS
                        onProgress(activeEngine.verifiedBytes(stream), stream.fileSize)
                    }
                }
            }
        } catch (error: IOException) {
            // The engine ends a response when a piece takes too long; the next pass asks for it again.
            log.w(error) { "Torrent download pass ended early" }
        }
    }

    /** Waits for the hash checks of the last pieces read; returns the verified bytes once they stop rising. */
    private suspend fun awaitVerification(
        activeEngine: NuvioEngine,
        stream: NuvioStream,
        onProgress: (verifiedBytes: Long, totalBytes: Long?) -> Unit,
    ): Long {
        var verifiedBytes = activeEngine.verifiedBytes(stream)
        var idleMs = 0L
        while (verifiedBytes < stream.fileSize && idleMs < VERIFICATION_IDLE_MS) {
            delay(VERIFICATION_POLL_MS)
            val latest = activeEngine.verifiedBytes(stream)
            idleMs = if (latest > verifiedBytes) 0L else idleMs + VERIFICATION_POLL_MS
            verifiedBytes = latest
        }
        onProgress(verifiedBytes, stream.fileSize)
        return verifiedBytes
    }

    private suspend fun NuvioEngine.verifiedBytes(stream: NuvioStream): Long =
        currentStreamStats(stream.id).verifiedFileBytes

    private fun moveFile(source: File, target: File, size: Long) {
        check(source.isFile && source.length() == size) { "The downloaded torrent file is missing" }
        target.delete()
        if (!source.renameTo(target)) {
            source.copyTo(target, overwrite = true)
            source.delete()
        }
    }

    private suspend fun reclaimCache(activeEngine: NuvioEngine) {
        try {
            activeEngine.reclaimDiskCache(0L)
        } catch (error: Exception) {
            log.w(error) { "Error clearing the download engine cache" }
        }
    }
}
