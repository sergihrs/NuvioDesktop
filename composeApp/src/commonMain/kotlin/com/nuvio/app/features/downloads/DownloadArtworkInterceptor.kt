package com.nuvio.app.features.downloads

import coil3.intercept.Interceptor
import coil3.request.ImageResult
import coil3.request.SuccessResult

/**
 * Loads a web image from a download's saved copy when there is one, so the artwork of downloads shows offline
 * wherever it appears (Downloads, Continue Watching, the player) while screens and saved progress keep the web URL,
 * which outlives the download. A copy that can't be read falls back to the web.
 */
class DownloadArtworkInterceptor(
    private val savedCopy: (url: String) -> String? = DownloadsRepository::localArtworkUri,
) : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val url = chain.request.data as? String ?: return chain.proceed()
        val copy = savedCopy(url) ?: return chain.proceed()
        return chain.withRequest(chain.request.newBuilder().data(copy).build()).proceed() as? SuccessResult
            ?: chain.proceed()
    }
}
