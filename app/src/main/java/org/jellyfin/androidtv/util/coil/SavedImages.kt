package org.jellyfin.androidtv.util.coil

import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.network.CacheStrategy
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.Options
import coil3.request.SuccessResult
import coil3.target.ViewTarget
import kotlinx.coroutines.delay
import timber.log.Timber
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps only images on the device, never error responses.
 *
 * By default Coil also keeps some errors, like "404 Not Found", and repeats them without asking the server again. An
 * image that was unavailable once then stays unavailable until the app's cache is cleared. Errors that were kept by an
 * earlier version of the app are requested again.
 */
@OptIn(ExperimentalCoilApi::class)
class ImagesOnlyCacheStrategy : CacheStrategy {
	override suspend fun read(
		cacheResponse: NetworkResponse,
		networkRequest: NetworkRequest,
		options: Options,
	): CacheStrategy.ReadResult =
		if (cacheResponse.isError) CacheStrategy.ReadResult(networkRequest)
		else CacheStrategy.DEFAULT.read(cacheResponse, networkRequest, options)

	override suspend fun write(
		cacheResponse: NetworkResponse?,
		networkRequest: NetworkRequest,
		networkResponse: NetworkResponse,
		options: Options,
	): CacheStrategy.WriteResult =
		if (networkResponse.isError) CacheStrategy.WriteResult.DISABLED
		else CacheStrategy.DEFAULT.write(cacheResponse, networkRequest, networkResponse, options)

	// 304 (not modified) confirms the image that is already kept
	private val NetworkResponse.isError get() = code !in 200 until 300 && code != 304
}

/**
 * How long to wait before requesting a failed image again.
 */
private val RETRY_DELAY = 1.seconds

/**
 * Load the image at [url] with [request]. When that fails the copy on the device, which may be damaged, is removed and
 * the image is requested from the server once more.
 */
suspend fun ImageLoader.loadWithRetry(request: ImageRequest, url: String): ImageResult {
	val result = enqueue(request).job.await()
	if (result is SuccessResult) return result

	delay(RETRY_DELAY)
	// The view is gone when the user already moved on
	if ((request.target as? ViewTarget<*>)?.view?.isAttachedToWindow == false) return result

	Timber.w("Requesting image again after it failed to load")
	diskCache?.remove(url)
	return enqueue(request.newBuilder().diskCachePolicy(CachePolicy.WRITE_ONLY).build()).job.await()
}
