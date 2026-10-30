package com.nuvio.app.features.downloads

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

class DownloadArtworkStorageTest {
    private val directory = Files.createTempDirectory("download-artwork").toFile()

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    @Test
    fun aSavedCopyLoadsFromItsFileUriAndGoesWithTheDownload() = runBlocking {
        val video = File(directory, "Show S01E01 Pilot_e1.mkv").toURI().toString()
        val bitmap = Bitmap().apply { allocPixels(ImageInfo.makeN32Premul(4, 4)) }
        val png = Image.makeFromBitmap(bitmap).encodeToData(EncodedImageFormat.PNG)!!.bytes
        DownloadArtworkStorage("$video.artwork").write("still.png", png)

        val result = ImageLoader(PlatformContext.INSTANCE).execute(
            ImageRequest.Builder(PlatformContext.INSTANCE).data(DownloadArtwork.fileUri(video, "still.png")).build(),
        )
        assertIs<SuccessResult>(result)

        DownloadArtwork.remove(video)
        assertFalse(File(directory, "Show S01E01 Pilot_e1.mkv.artwork").exists())
    }
}
