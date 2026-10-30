package com.nuvio.app.features.downloads

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamSubtitle
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopDownloadRemovalTest {
    private val server = VideoServer()
    private val downloadsDir: File
        get() = DesktopStorage.rootDir.resolve("downloads").toFile()

    @Before
    fun requireIsolatedStorage() {
        // The downloader writes below DesktopStorage; never let it touch real user data.
        assumeTrue("DesktopStorage is not isolated in a temporary directory", storageIsIsolated())
    }

    @After
    fun tearDown() {
        DownloadsRepository.clearLocalState()
        server.close()
        if (storageIsIsolated()) DesktopStorage.wipe()
    }

    @Test
    fun removingADownloadWhoseTransferEndsAfterTheCancelLeavesNoFile(): Unit = runBlocking {
        val item = item()
        val downloadedBytes = AtomicLong()
        val stopped = CompletableDeferred<String>()
        val handle = start(item, downloadedBytes, stopped)
        // The whole body arrives, but the response only ends after the download was deleted.
        val request = server.nextRequest()
        request.sendHeaders(chunked = true)
        request.send(BODY.size)
        awaitCondition { downloadedBytes.get() == BODY.size.toLong() }

        handle.cancel()
        DownloadsPlatformDownloader.removePartialFile(item, keepTorrentState = false)
        request.finish()

        assertEquals("paused", withTimeout(TIMEOUT_MS) { stopped.await() })
        awaitCondition { downloadsDir.list().isNullOrEmpty() }
        assertFalse(File(downloadsDir, item.fileName).exists())
    }

    @Test
    fun aRestartedDownloadWaitsForItsCancelledTaskToStop(): Unit = runBlocking {
        val item = item()
        val downloadedBytes = AtomicLong()
        val firstStopped = CompletableDeferred<String>()
        val first = start(item, downloadedBytes, firstStopped)
        val firstRequest = server.nextRequest()
        firstRequest.sendHeaders()
        firstRequest.send(CHUNK)
        awaitCondition { downloadedBytes.get() > 0L }

        first.cancel()
        val secondStopped = CompletableDeferred<String>()
        start(item, AtomicLong(), secondStopped)
        // The cancelled task is still blocked in its read; let it go only now.
        firstRequest.send(BODY.size)
        firstRequest.finish()

        val secondRequest = server.nextRequest()
        assertTrue(firstStopped.isCompleted, "The restarted task ran beside the cancelled one")
        assertEquals("paused", firstStopped.await())
        secondRequest.sendHeaders()
        secondRequest.send(BODY.size)
        secondRequest.finish()

        assertEquals("succeeded", withTimeout(TIMEOUT_MS) { secondStopped.await() })
        assertContentEquals(BODY, File(downloadsDir, item.fileName).readBytes())
    }

    @Test
    fun deletingAResumedDownloadStopsItEvenAfterThePausedTaskReportsBack(): Unit = runBlocking {
        val id = enqueue()
        val firstRequest = server.nextRequest()
        firstRequest.sendHeaders()
        firstRequest.send(CHUNK)
        awaitCondition { item(id)?.downloadedBytes?.let { it > 0L } == true }

        DownloadsRepository.pauseDownload(id)
        DownloadsRepository.resumeDownload(id)
        // The paused task wakes up, stops and reports that it paused, after the resumed task started.
        firstRequest.send(BODY.size)
        firstRequest.finish()

        val resumedRequest = server.nextRequest()
        assertEquals(DownloadStatus.Downloading, item(id)?.status)
        DownloadsRepository.cancelDownload(id)
        resumedRequest.sendHeaders()
        resumedRequest.send(BODY.size)
        resumedRequest.finish()

        awaitCondition { downloadsDir.list().isNullOrEmpty() }
        assertTrue(DownloadsRepository.uiState.value.items.isEmpty())
    }

    @Test
    fun deletingACompletedDownloadRemovesItsFileSubtitlesAndArtwork(): Unit = runBlocking {
        val id = enqueue(subtitles = listOf(StreamSubtitle(server.url("/en.srt"), "en", "English")))
        val request = server.nextRequest()
        request.sendHeaders()
        request.send(BODY.size)
        request.finish()
        awaitCondition { item(id)?.status == DownloadStatus.Completed }
        val video = File(URI(assertNotNull(item(id)?.localFileUri)))
        DownloadArtworkStorage("${video.toURI()}.artwork").write("poster.jpg", byteArrayOf(1))
        assertTrue(File(downloadsDir, "${video.name}.subtitles").isDirectory)

        DownloadsRepository.cancelDownload(id)

        awaitCondition { downloadsDir.list().isNullOrEmpty() }
    }

    @Test
    fun deletingTorrentDownloadsDiscardsTheEngineStateOnceNoUnfinishedOneNeedsIt(): Unit = runBlocking {
        assumeTrue("The download engine cache is not isolated", cacheIsIsolated())
        val resumeDirectory = DesktopStorage.rootDir
            .resolve("nuvio-engine/download-state/nuvio-engine-state/resume").toFile()
        val payloadDirectory = DesktopStorage.cacheDir.resolve("nuvio-engine-downloads/payload").toFile()
        fun engineFiles(hash: String) = listOf(
            File(resumeDirectory, "$hash.resume"),
            File(payloadDirectory, "$hash/Show/episode.mkv"),
        ).onEach { file ->
            file.parentFile.mkdirs()
            file.writeText(hash)
        }
        val seasonPack = engineFiles(TORRENT_HASH)
        val otherTorrent = engineFiles(OTHER_TORRENT_HASH)
        // Two paused episodes of one season pack.
        val episodes = listOf("episode-1", "episode-2").map { id ->
            item().copy(
                id = id,
                fileName = "$id.mkv",
                torrentSource = DownloadTorrentSource(infoHash = TORRENT_HASH.uppercase()),
                status = DownloadStatus.Paused,
            )
        }
        val partialFiles = episodes.map { File(downloadsDir, "${it.fileName}.part") }
        partialFiles.forEach { it.parentFile.mkdirs(); it.writeText("partial") }
        DownloadsStorage.savePayload(JsonObject(mapOf("items" to Json.encodeToJsonElement(episodes))).toString())
        DownloadsRepository.ensureLoaded()

        try {
            DownloadsRepository.cancelDownload("episode-1")
            awaitCondition { !partialFiles[0].exists() }
            delay(500) // The torrent state would go right after the partial file.
            assertTrue(seasonPack.all(File::exists), "The other episode still needs the torrent")

            DownloadsRepository.cancelDownload("episode-2")
            awaitCondition { seasonPack.none(File::exists) }
            assertFalse(partialFiles[1].exists())
            assertFalse(File(payloadDirectory, TORRENT_HASH).exists())
            assertTrue(otherTorrent.all(File::exists))
        } finally {
            payloadDirectory.parentFile.deleteRecursively()
        }
    }

    /** Starts [item]'s download; [outcome] gets how its task ended. */
    private fun start(item: DownloadItem, downloadedBytes: AtomicLong, outcome: CompletableDeferred<String>) =
        DownloadsPlatformDownloader.start(
            request = DownloadPlatformRequest(item),
            onProgress = { bytes, _ -> downloadedBytes.set(bytes) },
            onSuccess = { _, _ -> outcome.complete("succeeded") },
            onFailure = { message -> outcome.complete("failed: $message") },
            onPaused = { outcome.complete("paused") },
        )

    private fun enqueue(subtitles: List<StreamSubtitle> = emptyList()): String {
        DownloadsRepository.enqueueFromStream(
            contentType = "movie",
            videoId = "tt1",
            parentMetaId = "tt1",
            parentMetaType = "movie",
            title = "Movie",
            logo = null,
            poster = null,
            background = null,
            seasonNumber = null,
            episodeNumber = null,
            episodeTitle = null,
            episodeThumbnail = null,
            stream = StreamItem(
                name = "Movie 1080p",
                url = server.url("/video.mkv"),
                addonName = "Test",
                addonId = "test",
                externalSubtitles = subtitles,
            ),
        )
        return DownloadsRepository.uiState.value.items.single().id
    }

    private fun item(id: String): DownloadItem? = DownloadsRepository.uiState.value.items.firstOrNull { it.id == id }

    private fun item() = DownloadItem(
        id = "download-1",
        contentType = "movie",
        parentMetaId = "tt1",
        parentMetaType = "movie",
        videoId = "tt1",
        title = "Movie",
        streamTitle = "Movie 1080p",
        providerName = "Test",
        sourceUrl = server.url("/video.mkv"),
        fileName = "removal-movie.mkv",
        status = DownloadStatus.Downloading,
        createdAtEpochMs = 0L,
        updatedAtEpochMs = 0L,
    )

    private suspend fun awaitCondition(condition: () -> Boolean) {
        withTimeout(TIMEOUT_MS) {
            while (!condition()) delay(20)
        }
    }

    /** Serves [BODY] at /video.mkv, one exchange at a time under the test's control, and a subtitle at /en.srt. */
    private class VideoServer : AutoCloseable {
        private val requests = LinkedBlockingQueue<VideoRequest>()
        private val open = mutableListOf<VideoRequest>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/video.mkv") { exchange ->
                val request = VideoRequest(exchange)
                synchronized(open) { open += request }
                requests.put(request)
                request.awaitFinish()
            }
            createContext("/en.srt") { exchange ->
                val bytes = SRT.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }

        fun url(path: String) = "http://127.0.0.1:${server.address.port}$path"

        fun nextRequest(): VideoRequest =
            assertNotNull(requests.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS), "No download request arrived")

        override fun close() {
            synchronized(open) { open.forEach(VideoRequest::finish) }
            server.stop(0)
        }
    }

    private class VideoRequest(private val exchange: HttpExchange) {
        private val finished = CountDownLatch(1)
        private val rangeStart = exchange.requestHeaders.getFirst("Range")
            ?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
        private var position = rangeStart

        fun sendHeaders(chunked: Boolean = false) {
            val length = (BODY.size - rangeStart).toLong()
            if (rangeStart > 0) {
                exchange.responseHeaders.add("Content-Range", "bytes $rangeStart-${BODY.size - 1}/${BODY.size}")
            }
            exchange.sendResponseHeaders(if (rangeStart > 0) 206 else 200, if (chunked) 0 else length)
        }

        /** Sends the body up to [end]; a client that stopped reading ends it. */
        fun send(end: Int) {
            try {
                exchange.responseBody.write(BODY, position, end - position)
                exchange.responseBody.flush()
            } catch (_: IOException) {
            }
            position = end
        }

        fun finish() {
            runCatching { exchange.close() }
            finished.countDown()
        }

        fun awaitFinish() {
            finished.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
    }

    companion object {
        private const val TIMEOUT_MS = 10_000L
        private const val CHUNK = 64 * 1024
        private const val TORRENT_HASH = "95e7b1bf677e72d634c1a5f247b3eb18530a0274"
        private const val OTHER_TORRENT_HASH = "0630e5d3049d2ad7e0a41f97a440d80807ad1ab8"
        private const val SRT = "1\n00:00:01,000 --> 00:00:02,000\nHello\n"

        // Larger than the socket buffers, so a task that stopped reading can't leave the rest of it buffered.
        private val BODY = Random(1).nextBytes(8 * 1024 * 1024)
        private val temporaryRoot: Path =
            Paths.get(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize()

        @BeforeClass
        @JvmStatic
        fun isolateUserHome() {
            // Used by DesktopStorage when no XDG_CONFIG_HOME/XDG_CACHE_HOME override is present.
            System.setProperty("user.home", Files.createTempDirectory("nuvio-download-removal-test").toString())
        }

        private fun storageIsIsolated(): Boolean =
            DesktopStorage.rootDir.toAbsolutePath().normalize().startsWith(temporaryRoot)

        private fun cacheIsIsolated(): Boolean =
            DesktopStorage.cacheDir.toAbsolutePath().normalize().startsWith(temporaryRoot)
    }
}
