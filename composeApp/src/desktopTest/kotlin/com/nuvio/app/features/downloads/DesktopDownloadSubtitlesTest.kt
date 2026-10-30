package com.nuvio.app.features.downloads

import com.nuvio.app.core.storage.DesktopStorage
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
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopDownloadSubtitlesTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/video") { it.respond("video bytes") }
        createContext("/en.srt") { it.respond(SRT) }
        createContext("/fr.srt") { it.respond(SRT) }
        createContext("/de.forced.srt") { it.respond(SRT) }
        start()
    }

    @Before
    fun requireIsolatedStorage() {
        // The downloader writes below DesktopStorage; never let it touch real user data.
        assumeTrue("DesktopStorage is not isolated in a temporary directory", storageIsIsolated())
    }

    @After
    fun tearDown() {
        server.stop(0)
        if (storageIsIsolated()) DesktopStorage.wipe()
    }

    @Test
    fun downloadSavesSubtitlesNextToTheVideoAndRemovingItDeletesThem(): Unit = runBlocking {
        val item = item().copy(sourceSubtitles = listOf(StreamSubtitle(url("/en.srt"), "en", "English")))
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
    fun onlyTheChosenSubtitleLanguagesAreSavedAndForcedOnesAlways() {
        val subtitles = listOf(
            StreamSubtitle(url("/en.srt"), "eng", "English"),
            StreamSubtitle(url("/fr.srt"), "fre", "French"),
            StreamSubtitle(url("/de.forced.srt"), "ger", "German"),
        )
        val directory = Files.createTempDirectory("nuvio-download-languages").toFile()

        fun savedLanguages(subtitleLanguages: List<String>?): DownloadLanguages = runBlocking {
            val video = File(directory, "movie-${subtitleLanguages?.joinToString("-") ?: "all"}.mkv").toURI().toString()
            DownloadSubtitles.prepare(item().copy(sourceSubtitles = subtitles, subtitleLanguages = subtitleLanguages), video)
            DownloadSubtitles.savedLanguages(video)
        }

        assertEquals(
            DownloadLanguages(subtitles = listOf("fr"), forcedSubtitles = listOf("de")),
            savedLanguages(listOf("fr")),
        )
        assertEquals(
            DownloadLanguages(subtitles = listOf("en", "fr"), forcedSubtitles = listOf("de")),
            savedLanguages(null),
        )
        assertEquals(DownloadLanguages(forcedSubtitles = listOf("de")), savedLanguages(emptyList()))
        // The forced file's name marks it for the player too.
        val forcedFile = File(directory, "movie-fr.mkv.subtitles").list().orEmpty().single { "forced" in it }
        assertEquals("1.forced.srt", forcedFile)
        directory.deleteRecursively()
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

private fun HttpExchange.respond(body: String) {
    val bytes = body.toByteArray()
    sendResponseHeaders(200, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}
