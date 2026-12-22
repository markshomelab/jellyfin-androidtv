package org.jellyfin.androidtv.ui.player.photo

import android.content.res.Resources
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
		if (item != null && item.isClip) {
			Box(modifier = Modifier.fillMaxSize()) {
				// Songs have no picture of their own, so show their cover behind the (empty) player
				if (item.mediaType == MediaType.AUDIO) PhotoPlayerImage(item)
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

/** The address of the picture at screen size. The preloaded picture is only found again when the address is the same. */
fun BaseItemDto.getPhotoUrl(api: ApiClient, resources: Resources) = itemImages[ImageType.PRIMARY]?.getUrl(
	api = api,
	maxWidth = resources.displayMetrics.widthPixels,
	maxHeight = resources.displayMetrics.heightPixels,
)

@Composable
private fun PhotoPlayerImage(item: BaseItemDto?) {
	val api = koinInject<ApiClient>()
	val resources = LocalResources.current

	// Nothing to show until the first item has loaded
	if (item != null) {
		val image = item.itemImages[ImageType.PRIMARY]

		AsyncImage(
			url = item.getPhotoUrl(api, resources),
			blurHash = image?.blurHash,
			aspectRatio = image?.aspectRatio ?: 1f,
			modifier = Modifier
				.fillMaxSize()
		)
	}
}
