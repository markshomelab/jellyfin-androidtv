package org.jellyfin.androidtv.ui.player.photo

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import coil3.ImageLoader
import coil3.request.ImageRequest
import coil3.size.Precision
import kotlinx.coroutines.delay
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.MediaType
import org.koin.compose.koinInject
import kotlin.time.Duration.Companion.milliseconds

/**
 * How long a photo must be on screen before the next one is loaded, so quickly skipping through photos does not
 * download each of them twice.
 */
private val PRELOAD_DELAY = 250.milliseconds

/**
 * A request for the picture at [url] that an image view covering the screen can take from the image cache.
 */
fun photoPreloadRequest(context: Context, url: String): ImageRequest {
	val display = context.resources.displayMetrics

	return ImageRequest.Builder(context)
		.data(url)
		.size(display.widthPixels, display.heightPixels)
		// Same as an image view: small photos are not enlarged
		.precision(Precision.INEXACT)
		.build()
}

/**
 * Loads the picture of [item], the one that will be shown next, into the image cache. Stops when [item] changes.
 */
@Composable
fun PhotoPlayerPreload(item: BaseItemDto?) {
	val api = koinInject<ApiClient>()
	val imageLoader = koinInject<ImageLoader>()
	val context = LocalContext.current
	val resources = LocalResources.current

	// Videos do not show a picture
	val url = item?.takeIf { it.mediaType != MediaType.VIDEO }?.getPhotoUrl(api, resources)

	LaunchedEffect(url) {
		if (url == null) return@LaunchedEffect

		delay(PRELOAD_DELAY)
		imageLoader.execute(photoPreloadRequest(context, url))
	}
}
