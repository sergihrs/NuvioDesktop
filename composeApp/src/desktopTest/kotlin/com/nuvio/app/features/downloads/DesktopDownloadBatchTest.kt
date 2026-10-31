package com.nuvio.app.features.downloads

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.streams.StreamItem
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopDownloadBatchTest {
    private val server = EpisodeServer()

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
    fun aSeasonBatchLeavesDownloadedEpisodesAloneAndPromptsOnceForAllOfIt(): Unit = runBlocking {
        DownloadsRepository.enqueueFromStream(request(1))
        awaitCondition { episode(1)?.status == DownloadStatus.Completed }
        server.hold(3)
        server.hold(4)

        DownloadsRepository.downloadBatch((1..4).map(::request))

        awaitCondition { episode(4) != null && episode(2)?.status == DownloadStatus.Completed }
        val batch = (2..4).map { episode(it)!!.id }
        assertEquals(1, DownloadsRepository.uiState.value.items.count { it.episodeNumber == 1 })
        // The prompt follows the whole batch, also after one of its episodes finished.
        assertEquals(batch, DownloadsRepository.promptedDownloadIds.value)
        renderPrompt("03_prompt.png")

        // Dismissed, it stays away while the batch still downloads, and comes back once all of it is done.
        DownloadsRepository.dismissPrompt()
        server.release(3)
        awaitCondition { episode(3)?.status == DownloadStatus.Completed }
        assertTrue(DownloadsRepository.promptedDownloadIds.value.isEmpty())
        server.release(4)
        awaitCondition { episode(4)?.status == DownloadStatus.Completed }
        assertEquals(batch, DownloadsRepository.promptedDownloadIds.value)
    }

    private fun episode(number: Int): DownloadItem? =
        DownloadsRepository.uiState.value.items.firstOrNull { it.episodeNumber == number }

    private fun request(episode: Int) = DownloadRequest(
        target = DownloadTarget(
            contentType = "series",
            videoId = "tt-show:1:$episode",
            parentMetaId = "tt-show",
            parentMetaType = "series",
            title = "Show",
            logo = null,
            poster = null,
            background = null,
            seasonNumber = 1,
            episodeNumber = episode,
            episodeTitle = "Episode $episode",
        ),
        stream = StreamItem(
            name = "Show 1080p",
            url = server.url(episode),
            addonName = "Test",
            addonId = "test",
        ),
    )

    private fun renderPrompt(name: String) {
        val scene = ImageComposeScene(width = 900, height = 260, density = Density(1.5f)) {
            NuvioTheme(darkTheme = true) {
                Box(
                    modifier = Modifier.fillMaxSize().background(MaterialTheme.nuvio.colors.background),
                    contentAlignment = Alignment.Center,
                ) {
                    DownloadPrompt(enabled = true, onOpenDownloads = {})
                }
            }
        }
        try {
            repeat(60) { frame -> scene.render(frame * 16_000_000L) }
            val directory = File("build/reports/season-download").apply { mkdirs() }
            File(directory, name).writeBytes(scene.render(60 * 16_000_000L).encodeToData()!!.bytes)
        } finally {
            scene.close()
        }
    }

    private suspend fun awaitCondition(condition: () -> Boolean) {
        withTimeout(TIMEOUT_MS) {
            while (!condition()) delay(20)
        }
    }

    /** Serves a small file for each episode at /episode-N.mkv; a held episode answers once released. */
    private class EpisodeServer : AutoCloseable {
        private val gates = ConcurrentHashMap<Int, CountDownLatch>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/") { exchange ->
                val episode = exchange.requestURI.path.substringAfter("episode-").substringBefore('.').toInt()
                gates[episode]?.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                exchange.sendResponseHeaders(200, BODY.size.toLong())
                exchange.responseBody.use { it.write(BODY) }
            }
            start()
        }

        fun url(episode: Int) = "http://127.0.0.1:${server.address.port}/episode-$episode.mkv"

        fun hold(episode: Int) {
            gates[episode] = CountDownLatch(1)
        }

        fun release(episode: Int) {
            gates[episode]?.countDown()
        }

        override fun close() {
            gates.values.forEach(CountDownLatch::countDown)
            server.stop(0)
        }
    }

    companion object {
        private const val TIMEOUT_MS = 10_000L
        private val BODY = ByteArray(64 * 1024) { it.toByte() }
        private val temporaryRoot = Paths.get(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize()

        private fun storageIsIsolated(): Boolean =
            DesktopStorage.rootDir.toAbsolutePath().normalize().startsWith(temporaryRoot)

        @BeforeClass
        @JvmStatic
        fun isolateUserHome() {
            // Used by DesktopStorage when no XDG_CONFIG_HOME/XDG_CACHE_HOME override is present.
            System.setProperty("user.home", Files.createTempDirectory("nuvio-download-batch-test").toString())
        }
    }
}
