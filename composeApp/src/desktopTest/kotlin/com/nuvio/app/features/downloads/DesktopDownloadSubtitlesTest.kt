package com.nuvio.app.features.downloads

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.player.SubtitleAddonRequest
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamSubtitle
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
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
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopDownloadSubtitlesTest {
    @Volatile private var online = false

    // The subtitle paths asked for, besides the video.
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/video") { it.respond("video bytes") }
        createContext("/german.mkv") { it.respond(GERMAN_MATROSKA) }
        // Down until [online], then answers like an addon without subtitles for the title.
        createContext("/addon") { exchange ->
            if (online) exchange.respond("""{"subtitles":[]}""") else exchange.respond(503, "")
        }
        createContext("/flaky.srt") { exchange -> if (online) exchange.respond(SRT) else exchange.respond(503, "") }
        listOf("/en.srt", "/en-2.srt", "/en-3.srt", "/fr.srt", "/de.forced.srt", "/de.srt").forEach { path ->
            createContext(path) {
                requests += path
                it.respond(SRT)
            }
        }
        start()
    }

    @Before
    fun requireIsolatedStorage() {
        // The downloader writes below DesktopStorage; never let it touch real user data.
        assumeTrue("DesktopStorage is not isolated in a temporary directory", storageIsIsolated())
    }

    @After
    fun tearDown() {
        DownloadsRepository.clearLocalState()
        server.stop(0)
        if (storageIsIsolated()) DesktopStorage.wipe()
    }

    @Test
    fun downloadSavesSubtitlesNextToTheVideoAndRemovingItDeletesThem(): Unit = runBlocking {
        val item = item().copy(
            sourceSubtitles = listOf(StreamSubtitle(url("/en.srt"), "en", "English")),
            subtitleLanguages = listOf("en"),
        )
        val completed = CompletableDeferred<String>()
        DownloadsPlatformDownloader.start(
            request = DownloadPlatformRequest(item),
            onProgress = { _, _ -> },
            onSuccess = { localFileUri, _ -> completed.complete(localFileUri) },
            onFailure = { message -> completed.completeExceptionally(AssertionError(message)) },
            onPaused = {},
        )
        val localFileUri = withTimeout(10_000) { completed.await() }

        val track = DownloadSubtitles.localSubtitles(localFileUri).single()
        assertEquals("en", track.language)
        assertEquals("English", track.name)
        assertEquals(SRT, File(URI(track.url)).readText())

        DownloadsPlatformDownloader.removeFile(localFileUri)
        DownloadsPlatformDownloader.removePartialFile(item, keepTorrentState = false)
        withTimeout(10_000) {
            while (File(URI(localFileUri)).parentFile.listFiles().orEmpty().isNotEmpty()) delay(20)
        }
        assertTrue(DownloadSubtitles.localSubtitles(localFileUri).isEmpty())
    }

    @Test
    fun theUsersLanguagesAreSavedFirstAndTheAudioLanguagesOnceKnown(): Unit = runBlocking {
        val subtitles = listOf(
            StreamSubtitle(url("/missing.srt"), "eng", "Missing"),
            StreamSubtitle(url("/en.srt"), "eng", "English"),
            StreamSubtitle(url("/en-2.srt"), "eng", "English 2"),
            StreamSubtitle(url("/en-3.srt"), "eng", "English 3"),
            StreamSubtitle(url("/fr.srt"), "fre", "French"),
            StreamSubtitle(url("/de.forced.srt"), "ger", "German"),
            StreamSubtitle(url("/de.srt"), "ger", "German"),
        )
        val item = item().copy(sourceSubtitles = subtitles, subtitleLanguages = listOf("en"))
        val video = Files.createTempDirectory("nuvio-download-languages").resolve("movie.mkv").toUri().toString()

        DownloadSubtitles.prepare(item, video)
        // The best two English ones that load; no forced one, as none is English.
        assertEquals(listOf("English", "English 2"), DownloadSubtitles.localSubtitles(video).map { it.name })
        assertEquals(DownloadLanguages(subtitles = listOf("en")), DownloadSubtitles.savedLanguages(video))

        requests.clear()
        DownloadSubtitles.prepare(item, video, listOf("en", "de"))
        assertEquals(
            DownloadLanguages(subtitles = listOf("en", "de"), forcedSubtitles = listOf("de")),
            DownloadSubtitles.savedLanguages(video),
        )
        // English was saved before; the forced file's name marks it for the player too.
        assertEquals(listOf("/de.forced.srt", "/de.srt"), requests.sorted())
        val directory = File(URI(video).path + ".subtitles")
        assertEquals("3.forced.srt", directory.list().orEmpty().single { "forced" in it })

        requests.clear()
        DownloadSubtitles.prepare(item, video, listOf("de", "en"))
        assertTrue(requests.isEmpty())
        directory.parentFile.deleteRecursively()
    }

    @Test
    fun aLanguageIsTriedAgainUntilItsAddonAndSubtitlesAnswered(): Unit = runBlocking {
        val item = item().copy(
            subtitleRequests = listOf(SubtitleAddonRequest(url("/addon"), "addon", "Addon")),
            sourceSubtitles = listOf(StreamSubtitle(url("/flaky.srt"), "en", "English")),
            subtitleLanguages = listOf("en", "fr"),
        )
        val video = Files.createTempDirectory("nuvio-download-retry").resolve("movie.mkv").toUri().toString()

        DownloadSubtitles.prepare(item, video)
        assertTrue(DownloadSubtitles.hasPending(video))
        assertTrue(DownloadSubtitles.localSubtitles(video).isEmpty())

        online = true
        // The next call, whichever languages it asks for, fetches the pending ones.
        DownloadSubtitles.prepare(item, video, emptyList())
        // French has no subtitle at all, yet the addon answered: nothing is left to try.
        assertFalse(DownloadSubtitles.hasPending(video))
        assertEquals(listOf("English"), DownloadSubtitles.localSubtitles(video).map { it.name })
        File(URI(video)).parentFile.deleteRecursively()
    }

    @Test
    fun aFinishedDownloadSavesTheSubtitlesOfItsAudioLanguages(): Unit = runBlocking {
        DownloadsRepository.enqueueFromStream(
            DownloadRequest(
                target = DownloadTarget(
                    contentType = "movie",
                    videoId = "tt1",
                    parentMetaId = "tt1",
                    parentMetaType = "movie",
                    title = "Movie",
                    logo = null,
                    poster = null,
                    background = null,
                ),
                stream = StreamItem(
                    name = "Movie 1080p",
                    url = url("/german.mkv"),
                    addonName = "Test",
                    addonId = "test",
                    externalSubtitles = listOf(
                        StreamSubtitle(url("/en.srt"), "eng", "English"),
                        StreamSubtitle(url("/de.srt"), "ger", "German"),
                    ),
                ),
            ),
        )

        // No subtitle language is set, so only the file's German audio asks for subtitles.
        val described = withTimeout(10_000) {
            var item = DownloadsRepository.uiState.value.items.single()
            while (item.languages == null) {
                delay(20)
                item = DownloadsRepository.uiState.value.items.single()
            }
            item
        }
        assertEquals(DownloadLanguages(audio = listOf("de"), subtitles = listOf("de")), described.languages)
        assertEquals(listOf("German"), DownloadSubtitles.localSubtitles(described.localFileUri!!).map { it.name })
    }

    private fun item() = DownloadItem(
        id = "download-1",
        contentType = "movie",
        parentMetaId = "tt1",
        parentMetaType = "movie",
        videoId = "tt1",
        title = "Movie",
        streamTitle = "Movie 1080p",
        providerName = "Test",
        sourceUrl = url("/video"),
        fileName = "offline-movie.mkv",
        status = DownloadStatus.Downloading,
        createdAtEpochMs = 0L,
        updatedAtEpochMs = 0L,
    )

    private fun url(path: String) = "http://127.0.0.1:${server.address.port}$path"

    companion object {
        private const val SRT = "1\n00:00:01,000 --> 00:00:02,000\nHello\n"

        // The start of a Matroska file: EBML header, segment, tracks with one German audio track.
        private val GERMAN_MATROSKA = ("1A45DFA380" + "1853806791" + "1654AE6B8C" + "AE8A" + "838102" + "22B59C83676572")
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        private val temporaryRoot: Path =
            Paths.get(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize()

        @BeforeClass
        @JvmStatic
        fun isolateUserHome() {
            // Used by DesktopStorage when no XDG_CONFIG_HOME/APPDATA override is present.
            System.setProperty("user.home", Files.createTempDirectory("nuvio-download-subtitles-test").toString())
        }

        private fun storageIsIsolated(): Boolean =
            DesktopStorage.rootDir.toAbsolutePath().normalize().startsWith(temporaryRoot)
    }
}

private fun HttpExchange.respond(body: String) = respond(200, body)

private fun HttpExchange.respond(status: Int, body: String) = respond(body.toByteArray(), status)

private fun HttpExchange.respond(bytes: ByteArray, status: Int = 200) {
    sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}
