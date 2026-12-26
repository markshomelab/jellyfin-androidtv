package org.jellyfin.androidtv.ui.player.photo

import android.view.LayoutInflater
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.jellyfin.androidtv.R
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.audioApi
import org.jellyfin.sdk.api.client.extensions.videosApi
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.MediaType
import org.koin.compose.koinInject
import timber.log.Timber

/**
 * Plays a video or song inside the photo player, straight from the server file (no
 * transcoding), and reports through [onFinished] when it ends or cannot be played.
 *
 * Pauses while [playing] is false and while the app is in the background.
 *
 * One player exists per clip on screen and is released as soon as the clip leaves the screen.
 */
@OptIn(UnstableApi::class)
@Composable
fun PhotoPlayerClip(
	item: BaseItemDto,
	playing: Boolean,
	onFinished: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val context = LocalContext.current
	val api = koinInject<ApiClient>()
	val currentOnFinished = rememberUpdatedState(onFinished)

	val player = remember(item.id) {
		val url = when (item.mediaType) {
			MediaType.AUDIO -> api.audioApi.getAudioStreamUrl(itemId = item.id, static = true)
			else -> api.videosApi.getVideoStreamUrl(itemId = item.id, static = true)
		}

		val dataSourceFactory = DefaultHttpDataSource.Factory()
			.setAllowCrossProtocolRedirects(true)
			.setDefaultRequestProperties(
				mapOf(
					"Authorization" to AuthorizationHeaderBuilder.buildHeader(
						api.clientInfo.name,
						api.clientInfo.version,
						api.deviceInfo.id,
						api.deviceInfo.name,
						api.accessToken,
					)
				)
			)

		ExoPlayer.Builder(context)
			.setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
			.build()
			.apply {
				setMediaItem(MediaItem.fromUri(url))
				prepare()
			}
	}

	DisposableEffect(player) {
		val listener = object : Player.Listener {
			override fun onPlaybackStateChanged(playbackState: Int) {
				if (playbackState == Player.STATE_ENDED) currentOnFinished.value()
			}

			override fun onPlayerError(error: PlaybackException) {
				Timber.w(error, "Unable to play ${item.id} in slideshow, skipping")
				currentOnFinished.value()
			}
		}
		player.addListener(listener)

		onDispose {
			player.removeListener(listener)
			player.release()
		}
	}

	// Declared after the effect that releases the player, so it is stopped before it is released
	LifecycleStartEffect(player, playing) {
		player.playWhenReady = playing
		onStopOrDispose { player.playWhenReady = false }
	}

	// Songs play without a video surface so the cover image behind them stays visible
	if (item.mediaType == MediaType.VIDEO) {
		AndroidView(
			factory = { viewContext ->
				// Inflated from XML because the surface type can only be chosen there
				(LayoutInflater.from(viewContext).inflate(R.layout.photo_player_clip, null) as PlayerView).apply {
					// Always show the whole picture, letterboxed or pillarboxed, never cropped
					resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
					this.player = player
				}
			},
			modifier = modifier.fillMaxSize(),
		)
	}
}
