package org.jellyfin.androidtv.ui.player.photo

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.decode.BlackholeDecoder
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.size.Precision
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jellyfin.androidtv.util.isLowRamDevice
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.MediaType
import org.koin.compose.koinInject
import kotlin.time.Duration.Companion.milliseconds

/**
 * How long a photo must be on screen before the next ones are loaded, so quickly skipping through photos does not
 * download each of them twice.
 */
private val PRELOAD_DELAY = 250.milliseconds

/**
 * How many of the next items are loaded early. The nearest ones are kept in memory, ready to show. The others are only
 * downloaded, so a slow server or network does not hold up the slideshow.
 */
const val PHOTO_PRELOAD_COUNT = 8

/**
 * Most photos kept in memory early. A photo takes about 8 MB at 1080p and 33 MB at 4K.
 */
private const val PHOTO_PRELOAD_MEMORY_COUNT = 3

/** The same for devices with little memory. */
private const val PHOTO_PRELOAD_MEMORY_COUNT_LOW_RAM = 1

private const val BYTES_PER_PIXEL = 4

/** A picture to load early, either ready to show ([inMemory]) or only downloaded to the device. */
data class PhotoPreload(val url: String, val inMemory: Boolean)

/**
 * How many photos of [width] by [height] pixels can be kept in memory early. Never more than fit in half of the image
 * cache, which is [memoryCacheSize] bytes and also holds the photo on screen and the pictures of the grid.
 */
fun photosToKeepInMemory(memoryCacheSize: Long, width: Int, height: Int, lowRam: Boolean): Int {
	val limit = if (lowRam) PHOTO_PRELOAD_MEMORY_COUNT_LOW_RAM else PHOTO_PRELOAD_MEMORY_COUNT
	val photoSize = width.toLong() * height * BYTES_PER_PIXEL
	if (photoSize <= 0) return 0
	return (memoryCacheSize / 2 / photoSize).coerceAtMost(limit.toLong()).toInt()
}

/**
 * A request for the picture at [url] that an image view covering the screen can take from the image cache. When not
 * [inMemory] the picture is only downloaded.
 */
@OptIn(ExperimentalCoilApi::class)
fun photoPreloadRequest(context: Context, url: String, inMemory: Boolean = true): ImageRequest {
	val display = context.resources.displayMetrics

	return ImageRequest.Builder(context)
		.data(url)
		.size(display.widthPixels, display.heightPixels)
		// Same as an image view: small photos are not enlarged
		.precision(Precision.INEXACT)
		.apply {
			if (!inMemory) {
				memoryCachePolicy(CachePolicy.DISABLED)
				decoderFactory(BlackholeDecoder.Factory())
			}
		}
		.build()
}

/**
 * Loads pictures one at a time, the first one to be shown first. Must be used from the main thread, [load] must not throw.
 */
class PhotoPreloader(
	private val scope: CoroutineScope,
	private val load: suspend (PhotoPreload) -> Unit,
) {
	private var wanted = emptyList<PhotoPreload>()
	private val finished = mutableSetOf<PhotoPreload>()
	private var current: PhotoPreload? = null
	private var job: Job? = null

	/**
	 * Load [preloads] and forget about earlier ones. A picture that is loading and still wanted is not interrupted.
	 */
	fun update(preloads: List<PhotoPreload>) {
		wanted = preloads
		finished.retainAll(preloads.toSet())

		if (job?.isActive == true && preloads.any { it.url == current?.url }) return

		job?.cancel()
		current = next() ?: return
		job = scope.launch {
			delay(PRELOAD_DELAY)
			while (true) {
				val preload = next() ?: break
				current = preload
				load(preload)
				finished += preload
			}
		}
	}

	private fun next() = wanted.firstOrNull { it !in finished }
}

/**
 * Loads the pictures of [items], the ones that will be shown next, before they are needed.
 */
@Composable
fun PhotoPlayerPreload(items: List<BaseItemDto>) {
	val api = koinInject<ApiClient>()
	val imageLoader = koinInject<ImageLoader>()
	val context = LocalContext.current
	val resources = LocalResources.current
	val scope = rememberCoroutineScope()

	val preloader = remember(scope, imageLoader, context) {
		PhotoPreloader(scope) { imageLoader.execute(photoPreloadRequest(context, it.url, it.inMemory)) }
	}
	val preloads = remember(items, resources) {
		val display = resources.displayMetrics
		val inMemory = photosToKeepInMemory(
			memoryCacheSize = imageLoader.memoryCache?.maxSize ?: 0,
			width = display.widthPixels,
			height = display.heightPixels,
			lowRam = context.isLowRamDevice,
		)

		items
			// Videos do not show a picture
			.filter { it.mediaType != MediaType.VIDEO }
			.mapNotNull { it.getPhotoUrl(api, resources) }
			.distinct()
			.mapIndexed { index, url -> PhotoPreload(url, index < inMemory) }
	}

	LaunchedEffect(preloader, preloads) {
		preloader.update(preloads)
	}
}
