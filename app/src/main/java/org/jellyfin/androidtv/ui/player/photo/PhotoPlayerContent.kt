package org.jellyfin.androidtv.ui.player.photo

import android.content.res.Resources
import android.graphics.ImageDecoder
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.network.HttpException
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.ui.base.LocalTextStyle
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.composable.AsyncImage
import org.jellyfin.androidtv.util.AndroidVersion
import org.jellyfin.androidtv.util.apiclient.getUrl
import org.jellyfin.androidtv.util.apiclient.itemImages
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.MediaType
import org.koin.compose.koinInject
import java.io.IOException
import java.util.UUID

@Composable
fun PhotoPlayerContent(
	item: BaseItemDto?,
	pausedClip: UUID? = null,
	onClipFinished: (BaseItemDto) -> Unit = {},
) {
	val currentId = item?.id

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
					// Silent as soon as the next item starts to appear
					playing = item.id == currentId && item.id != pausedClip,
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
		var error by remember(item.id) { mutableStateOf<Throwable?>(null) }

		AsyncImage(
			url = item.getPhotoUrl(api, resources),
			blurHash = image?.blurHash,
			aspectRatio = image?.aspectRatio ?: 1f,
			onFailed = { error = it },
			modifier = Modifier
				.fillMaxSize()
		)

		error?.let { PhotoPlayerError(it) }
	}
}

/** Says why a photo can't be shown, instead of leaving the screen black. */
@Composable
private fun PhotoPlayerError(error: Throwable) = Box(
	contentAlignment = Alignment.Center,
	modifier = Modifier.fillMaxSize(),
) {
	Text(
		text = when {
			error is HttpException -> stringResource(R.string.msg_photo_failed_server, error.response.code)
			// An unreadable picture is an IOException too
			error is IOException && !(AndroidVersion.isAtLeastP && error is ImageDecoder.DecodeException) ->
				stringResource(R.string.msg_photo_failed_connection)
			else -> stringResource(R.string.msg_photo_failed_unreadable)
		},
		style = LocalTextStyle.current.copy(
			color = Color.White,
			fontSize = 18.sp,
		),
		modifier = Modifier
			.background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(8.dp))
			.padding(horizontal = 16.dp, vertical = 8.dp),
	)
}
