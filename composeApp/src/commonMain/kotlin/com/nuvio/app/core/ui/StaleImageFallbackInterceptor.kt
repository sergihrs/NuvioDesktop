package com.nuvio.app.core.ui

import coil3.intercept.Interceptor
import coil3.network.HttpException
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.SuccessResult

/**
 * Shows the disk-cached copy of a web image when the server can't be reached, however old the copy is.
 *
 * Coil asks the server whether a cached image is still current once its cache headers run out (at once for hosts
 * that send none) and fails when that request does, so offline even images on disk would not show. The retry only
 * reads the cache; an error the server answered with stays an error.
 */
class StaleImageFallbackInterceptor : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val result = chain.proceed()
        val request = chain.request
        if (
            result !is ErrorResult ||
            result.throwable is HttpException ||
            !request.networkCachePolicy.readEnabled ||
            !request.diskCachePolicy.readEnabled ||
            !request.data.toString().startsWith("http", ignoreCase = true)
        ) {
            return result
        }
        val cachedOnly = request.newBuilder().networkCachePolicy(CachePolicy.DISABLED).build()
        return chain.withRequest(cachedOnly).proceed() as? SuccessResult ?: result
    }
}
