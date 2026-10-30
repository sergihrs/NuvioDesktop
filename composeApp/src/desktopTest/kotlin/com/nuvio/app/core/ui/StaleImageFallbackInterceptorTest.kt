package com.nuvio.app.core.ui

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.network.cachecontrol.CacheControlCacheStrategy
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.ErrorResult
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

class StaleImageFallbackInterceptorTest {
    private val cacheDirectory = Files.createTempDirectory("stale-image-cache").toFile()
    private val diskCache = DiskCache.Builder().directory(cacheDirectory).build()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private var status = 200

    @AfterTest
    fun cleanUp() {
        server.stop(0)
        cacheDirectory.deleteRecursively()
    }

    @Test
    fun aCachedImageShowsWhenTheServerCantBeReached() = runBlocking<Unit> {
        val url = serveImage()
        load(url, withFallback = true)
        server.stop(0)

        assertIs<ErrorResult>(load(url, withFallback = false))
        assertIs<SuccessResult>(load(url, withFallback = true))
    }

    @Test
    fun anErrorTheServerAnswersStaysAnError() = runBlocking<Unit> {
        val url = serveImage()
        load(url, withFallback = true)
        status = 404

        assertIs<ErrorResult>(load(url, withFallback = true))
    }

    /** Serves a PNG the way TheTVDB does: no cache lifetime, so every load asks the server again. */
    private fun serveImage(): String {
        val bitmap = Bitmap().apply { allocPixels(ImageInfo.makeN32Premul(4, 4)) }
        val png = Image.makeFromBitmap(bitmap).encodeToData(EncodedImageFormat.PNG)!!.bytes
        server.createContext("/poster.png") { exchange ->
            exchange.responseHeaders.add("Content-Type", "image/png")
            exchange.responseHeaders.add("ETag", "\"poster\"")
            exchange.sendResponseHeaders(status, png.size.toLong())
            exchange.responseBody.use { it.write(png) }
        }
        server.start()
        return "http://127.0.0.1:${server.address.port}/poster.png"
    }

    private suspend fun load(url: String, withFallback: Boolean) =
        ImageLoader.Builder(PlatformContext.INSTANCE)
            .diskCache(diskCache)
            .components {
                if (withFallback) add(StaleImageFallbackInterceptor())
                add(KtorNetworkFetcherFactory(cacheStrategy = { CacheControlCacheStrategy() }))
            }
            .build()
            .execute(
                ImageRequest.Builder(PlatformContext.INSTANCE)
                    .data(url)
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .build(),
            )
}
