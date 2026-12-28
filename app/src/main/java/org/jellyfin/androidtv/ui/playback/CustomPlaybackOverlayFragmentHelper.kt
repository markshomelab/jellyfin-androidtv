package org.jellyfin.androidtv.ui.playback

import android.view.View
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.data.model.DataRefreshService
import org.jellyfin.androidtv.data.repository.ItemMutationRepository
import org.jellyfin.androidtv.ui.GuideChannelHeader
import org.jellyfin.androidtv.ui.asTimerInfoDto
import org.jellyfin.androidtv.ui.browsing.BrowseGridFragment
import org.jellyfin.androidtv.ui.browsing.findParentFolder
import org.jellyfin.androidtv.ui.livetv.TvManager
import org.jellyfin.androidtv.ui.player.photo.FolderOpeningNotice
import org.jellyfin.androidtv.ui.player.photo.getFolderDestination
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.liveTvApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration

private var openFolderJob: Job? = null

fun CustomPlaybackOverlayFragment.toggleFavorite() {
	val header = mSelectedProgramView as? GuideChannelHeader
	val channel = header?.channel ?: return

	val itemMutationRepository by inject<ItemMutationRepository>()
	val dataRefreshService by inject<DataRefreshService>()

	lifecycleScope.launch {
		runCatching {
			val userData = itemMutationRepository.setFavorite(
				item = header.channel.id,
				favorite = !(channel.userData?.isFavorite ?: false)
			)

			header.channel = header.channel.copy(userData = userData)
			header.findViewById<View>(R.id.favImage).isVisible = userData.isFavorite
			dataRefreshService.lastFavoriteUpdate = Instant.now()
		}
	}
}

fun CustomPlaybackOverlayFragment.refreshSelectedProgram() {
	val api by inject<ApiClient>()

	viewLifecycleOwnerLiveData.value?.lifecycleScope?.launch {
		runCatching {
			val item = withContext(Dispatchers.IO) {
				api.userLibraryApi.getItem(mSelectedProgram.id).content
			}
			mSelectedProgram = item
		}.onFailure { error ->
			if (error is CancellationException) throw error
			Timber.e(error, "Unable to get program details")
		}

		detailUpdateInternal();
	}
}

fun CustomPlaybackOverlayFragment.playChannel(id: UUID) {
	val api by inject<ApiClient>()
	val playbackControllerContainer by inject<PlaybackControllerContainer>()

	viewLifecycleOwnerLiveData.value?.lifecycleScope?.launch {
		runCatching {
			withContext(Dispatchers.IO) {
				api.userLibraryApi.getItem(id).content
			}
		}.fold(
			onSuccess = { channel ->
				playbackControllerContainer.playbackController?.setItems(listOf(channel))
				playbackControllerContainer.playbackController?.play(0)
			},
			onFailure = { error ->
				if (error is CancellationException) throw error
				Toast.makeText(
					requireContext(),
					getString(R.string.msg_video_playback_error),
					Toast.LENGTH_LONG
				).show()

				closePlayer()
			},
		)
	}
}

fun CustomPlaybackOverlayFragment.cancelTimer(id: String) {
	val api by inject<ApiClient>()
	val playbackControllerContainer by inject<PlaybackControllerContainer>()

	viewLifecycleOwnerLiveData.value?.lifecycleScope?.launch {
		runCatching {
			withContext(Dispatchers.IO) {
				api.liveTvApi.cancelTimer(id)
			}
		}.fold(
			onSuccess = {
				Toast.makeText(
					requireContext(),
					getString(R.string.msg_recording_cancelled),
					Toast.LENGTH_LONG
				).show()
				playbackControllerContainer.playbackController?.updateTvProgramInfo()
				TvManager.forceReload()
			},
			onFailure = { error ->
				if (error is CancellationException) throw error
				Toast.makeText(
					requireContext(),
					getString(R.string.msg_unable_to_cancel),
					Toast.LENGTH_LONG
				).show()

				closePlayer()
			},
		)
	}
}

fun CustomPlaybackOverlayFragment.cancelSeriesTimer(id: String) {
	val api by inject<ApiClient>()
	val playbackControllerContainer by inject<PlaybackControllerContainer>()

	viewLifecycleOwnerLiveData.value?.lifecycleScope?.launch {
		runCatching {
			withContext(Dispatchers.IO) {
				api.liveTvApi.cancelSeriesTimer(id)
			}
		}.fold(
			onSuccess = {
				Toast.makeText(
					requireContext(),
					getString(R.string.msg_recording_cancelled),
					Toast.LENGTH_LONG
				).show()
				playbackControllerContainer.playbackController?.updateTvProgramInfo()
				TvManager.forceReload()
			},
			onFailure = { error ->
				if (error is CancellationException) throw error
				Toast.makeText(
					requireContext(),
					getString(R.string.msg_unable_to_cancel),
					Toast.LENGTH_LONG
				).show()

				closePlayer()
			},
		)
	}
}

fun CustomPlaybackOverlayFragment.recordProgram(program: BaseItemDto, isSeries: Boolean) {
	val api by inject<ApiClient>()
	val playbackControllerContainer by inject<PlaybackControllerContainer>()

	viewLifecycleOwnerLiveData.value?.lifecycleScope?.launch {
		runCatching {
			withContext(Dispatchers.IO) {
				val defaultTimer by api.liveTvApi.getDefaultTimer(program.id.toString())

				if (isSeries) {
					api.liveTvApi.createSeriesTimer(defaultTimer)
				} else {
					api.liveTvApi.createTimer(defaultTimer.asTimerInfoDto())
				}
			}
		}.fold(
			onSuccess = {
				Toast.makeText(
					requireContext(),
					getString(R.string.msg_set_to_record),
					Toast.LENGTH_LONG
				).show()
				playbackControllerContainer.playbackController?.updateTvProgramInfo()
				TvManager.forceReload()
			},
			onFailure = { error ->
				if (error is CancellationException) throw error
				Toast.makeText(
					requireContext(),
					getString(R.string.msg_unable_to_create_recording),
					Toast.LENGTH_LONG
				).show()
			}
		)
	}
}

/**
 * Open the folder that holds [item] in place of the player. The video keeps playing until the folder is known, so
 * nothing is interrupted when the server can't tell.
 */
fun CustomPlaybackOverlayFragment.openContainingFolder(item: BaseItemDto) {
	if (openFolderJob?.isActive == true) return

	val api by inject<ApiClient>()
	val context = requireContext().applicationContext
	val owner = viewLifecycleOwner
	var folderName: String? = null
	FolderOpeningNotice.start(context) { folderName }

	openFolderJob = owner.lifecycleScope.launch {
		try {
			val folder = findParentFolder(api, item.id, item.parentId)
			folderName = folder.name
			val destination = getFolderDestination(folder)

			// Navigating while the app is in the background crashes, so wait until it is on screen
			owner.lifecycle.withStarted {
				val opened = leaveForFolder(destination)
				// Only a new folder grid takes the notice away by itself
				if (!opened || destination.fragment != BrowseGridFragment::class) FolderOpeningNotice.finished()
			}
		} catch (err: CancellationException) {
			FolderOpeningNotice.finished()
			throw err
		} catch (err: Exception) {
			FolderOpeningNotice.finished()
			Timber.e(err, "Unable to open the folder of ${item.id}")
			val reason = err.message ?: err.javaClass.simpleName
			Toast.makeText(context, context.getString(R.string.msg_open_containing_folder_failed, reason), Toast.LENGTH_LONG).show()
		}
	}
}

fun CustomPlaybackOverlayFragment.askToSkip(position: Duration) {
	binding.skipOverlay.targetPosition = position
}
