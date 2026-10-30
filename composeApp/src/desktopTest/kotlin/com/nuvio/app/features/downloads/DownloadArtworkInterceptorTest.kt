package com.nuvio.app.features.downloads

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

class DownloadArtworkInterceptorTest {
    private val directory = Files.createTempDirectory("download-artwork").toFile()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val webUrl = "http://127.0.0.1:${server.address.port}/poster.png"
    private val png = Image.makeFromBitmap(Bitmap().apply { allocPixels(ImageInfo.makeN32Premul(4, 4)) })
        .encodeToData(EncodedImageFormat.PNG)!!.bytes

    @AfterTest
    fun cleanUp() {
        server.stop(0)
        directory.deleteRecursively()
    }

    @Test
    fun aSavedCopyShowsWithoutTheWeb() = runBlocking<Unit> {
        val copy = directory.resolve("poster.png").apply { writeBytes(png) }.toURI().toString()
        server.stop(0)

        assertIs<SuccessResult>(load { url -> copy.takeIf { url == webUrl } })
    }

    @Test
    fun aMissingCopyFallsBackToTheWeb() = runBlocking<Unit> {
        server.createContext("/poster.png") { exchange ->
            exchange.responseHeaders.add("Content-Type", "image/png")
            exchange.sendResponseHeaders(200, png.size.toLong())
            exchange.responseBody.use { it.write(png) }
        }
        server.start()

        assertIs<SuccessResult>(load { directory.resolve("gone.png").toURI().toString() })
    }

    private suspend fun load(savedCopy: (String) -> String?) =
        ImageLoader.Builder(PlatformContext.INSTANCE)
            .components {
                add(DownloadArtworkInterceptor(savedCopy))
                add(KtorNetworkFetcherFactory())
            }
            .build()
            .execute(
                ImageRequest.Builder(PlatformContext.INSTANCE)
                    .data(webUrl)
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .build(),
            )
}
