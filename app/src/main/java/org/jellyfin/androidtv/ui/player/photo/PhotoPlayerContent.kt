package org.jellyfin.androidtv.ui.player.photo

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import org.jellyfin.androidtv.ui.composable.AsyncImage
import org.jellyfin.androidtv.util.apiclient.getUrl
import org.jellyfin.androidtv.util.apiclient.itemImages
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.MediaType
import org.koin.compose.koinInject

@Composable
fun PhotoPlayerContent(
	item: BaseItemDto?,
	onClipFinished: (BaseItemDto) -> Unit = {},
) {
	AnimatedContent(
		targetState = item,
		transitionSpec = {
			fadeIn() togetherWith fadeOut()
		}
	) { item ->
		// Songs play here; videos open in the regular video player and show their picture here
		if (item != null && item.mediaType == MediaType.AUDIO) {
			Box(modifier = Modifier.fillMaxSize()) {
				// Songs have no picture of their own, so show their cover behind the (empty) player
				PhotoPlayerImage(item)
				PhotoPlayerClip(
					item = item,
					onFinished = { onClipFinished(item) },
				)
			}
		} else {
			PhotoPlayerImage(item)
		}
	}
}

@Composable
private fun PhotoPlayerImage(item: BaseItemDto?) {
	val api = koinInject<ApiClient>()
	val resources = LocalResources.current

	// Nothing to show until the first item has loaded
	if (item != null) {
		val image = item.itemImages[ImageType.PRIMARY]

		AsyncImage(
			url = image?.getUrl(
				api = api,
				maxWidth = resources.displayMetrics.widthPixels,
				maxHeight = resources.displayMetrics.heightPixels,
			),
			blurHash = image?.blurHash,
			aspectRatio = image?.aspectRatio ?: 1f,
			modifier = Modifier
				.fillMaxSize()
		)
	}
}
