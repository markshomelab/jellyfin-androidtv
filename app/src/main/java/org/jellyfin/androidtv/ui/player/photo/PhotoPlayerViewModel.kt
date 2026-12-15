package org.jellyfin.androidtv.ui.player.photo

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.data.repository.ItemRepository
import org.jellyfin.androidtv.preference.UserPreferences
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.SortOrder
import java.util.UUID
import org.jellyfin.sdk.model.extensions.ticks
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How far before its end a video may be left and still count as played to the end.
 */
private val VIDEO_END_TOLERANCE = 3.seconds

class PhotoPlayerViewModel(
	private val api: ApiClient,
	private val userPreferences: UserPreferences,
) : ViewModel() {
	private var album: PhotoAlbum = ListPhotoAlbum(emptyList())
	private var albumIndex = -1
	private var navigationJob: Job? = null

	private val _currentItem = MutableStateFlow<BaseItemDto?>(null)
	val currentItem = _currentItem.asStateFlow()

	private val _settingsVisible = MutableStateFlow(false)
	val settingsVisible = _settingsVisible.asStateFlow()

	suspend fun loadItem(id: UUID, sortBy: Collection<ItemSortBy>, sortOrder: SortOrder) {
		// Load requested item
		val itemResponse = withContext(Dispatchers.IO) {
			api.userLibraryApi.getItem(itemId = id).content
		}
		_currentItem.value = itemResponse

		val albumResponse = withContext(Dispatchers.IO) {
			api.itemsApi.getItems(
				parentId = itemResponse.parentId,
				includeItemTypes = setOf(BaseItemKind.PHOTO),
				fields = ItemRepository.itemFields,
				sortBy = sortBy,
				sortOrder = listOf(sortOrder),
			).content
		}
		album = ListPhotoAlbum(albumResponse.items)
		albumIndex = albumResponse.items.indexOfFirst { it.id == id }

		// In some rare cases the album of the image might be empty when the
		// files are considered invalid by the server
		if (album.size == 0) {
			album = ListPhotoAlbum(listOf(itemResponse))
			albumIndex = 0
		}
	}

	/**
	 * Load every photo, video and song in the library [libraryId], shuffled together. The counts
	 * are what the caller found there.
	 */
	suspend fun loadLibraryShuffle(libraryId: UUID, photos: Int, videos: Int, songs: Int) =
		startAlbum(LibraryShufflePhotoAlbum(api, libraryId, photos, videos, songs, viewModelScope))

	/**
	 * Show the photos, videos and songs [ids] in the given order.
	 */
	suspend fun loadShuffledIds(ids: List<UUID>) = startAlbum(IdListPhotoAlbum(api, ids, viewModelScope))

	private suspend fun startAlbum(newAlbum: PhotoAlbum) {
		album = newAlbum
		albumIndex = 0
		setCurrentItem(firstAvailable(0, 1))
		newAlbum.prefetch(1)
	}

	/**
	 * Find the first photo that still exists, starting at [start] and moving by [step]. Updates
	 * [albumIndex] to its position.
	 */
	private suspend fun firstAvailable(start: Int, step: Int): BaseItemDto? {
		val size = album.size
		var index = start
		repeat(minOf(size, 10)) {
			val item = album.get(index)
			if (item != null) {
				albumIndex = index
				return item
			}
			index = Math.floorMod(index + step, size)
		}
		return null
	}

	// Album actions

	private suspend fun move(step: Int) {
		val size = album.size
		if (size == 0) return

		val item = runCatching { firstAvailable(Math.floorMod(albumIndex + step, size), step) }.getOrNull()
		if (item != null) setCurrentItem(item)

		// Get the photo after this one ready while this one is on screen
		album.prefetch(Math.floorMod(albumIndex + step, size))
	}

	private fun navigate(step: Int) {
		navigationJob?.cancel()
		navigationJob = viewModelScope.launch {
			move(step)
			restartPresentation()
		}
	}

	fun showNext() = navigate(1)

	fun showPrevious() = navigate(-1)

	private fun setCurrentItem(item: BaseItemDto?) {
		_finishedClip.value = null
		_currentItem.value = item
		// Videos open in the regular video player, with all of its controls
		if (item?.mediaType == MediaType.VIDEO) _videoToPlay.value = item
	}

	// Videos and songs

	private val _finishedClip = MutableStateFlow<UUID?>(null)

	private val _videoToPlay = MutableStateFlow<BaseItemDto?>(null)

	/** A video the screen should open in the regular video player, or null. */
	val videoToPlay = _videoToPlay.asStateFlow()

	private var handedOffVideo: BaseItemDto? = null
	private var handedOffAt = 0L

	/** Called by the screen right before it opens [item] in the regular video player. */
	fun onVideoHandedOff(item: BaseItemDto) {
		_videoToPlay.value = null
		handedOffVideo = item
		handedOffAt = SystemClock.elapsedRealtime()
	}

	/**
	 * Called when the screen is shown again. After a video that played to the end the slideshow
	 * moves on. When the video was left early with Back, the slideshow pauses on it instead, so
	 * Back once more leaves the shuffle and Right continues it.
	 */
	fun onReturnedFromVideo() {
		val item = handedOffVideo ?: return
		handedOffVideo = null

		val watched = (SystemClock.elapsedRealtime() - handedOffAt).milliseconds
		val runtime = item.runTimeTicks?.ticks
		val playedToEnd = runtime == null || watched >= runtime - VIDEO_END_TOLERANCE

		when {
			!playedToEnd -> stopPresentation()
			presentationActive.value -> _finishedClip.value = item.id
			else -> showNext()
		}
	}

	/** Called by the player when the video or song [id] ended or could not be played. */
	fun onClipFinished(id: UUID) {
		_finishedClip.value = id
	}

	// Presentation

	private var presentationJob: Job? = null
	private val _presentationActive = MutableStateFlow(false)
	val presentationActive = _presentationActive.asStateFlow()

	fun createPresentationJob() = viewModelScope.launch {
		val photoPlayerPresentationDelay = userPreferences[UserPreferences.photoPlayerPresentationDelay].milliseconds

		while (isActive) {
			val item = currentItem.value
			if (item != null && item.mediaType == MediaType.VIDEO) {
				// Wait however long the video is watched in the regular player
				_finishedClip.first { it == item.id }
			} else if (item != null && item.isClip) {
				// Play songs to the end (or skip them if they fail), with a safety limit in case the
				// player never reports back
				val limit = item.runTimeTicks?.ticks?.plus(30.seconds) ?: 15.minutes
				withTimeoutOrNull(limit) { _finishedClip.first { it == item.id } }
			} else {
				delay(photoPlayerPresentationDelay)
			}
			move(1)
		}
	}

	fun startPresentation() {
		if (presentationActive.value) return
		_presentationActive.value = true

		presentationJob = createPresentationJob()
	}

	fun restartPresentation() {
		if (!presentationActive.value) return

		presentationJob?.cancel()
		presentationJob = createPresentationJob()
	}

	fun stopPresentation() {
		if (!presentationActive.value) return

		presentationJob?.cancel()
		presentationJob = null
		_presentationActive.value = false
	}

	fun togglePresentation() {
		if (presentationActive.value) stopPresentation()
		else startPresentation()
	}

	fun setSettingsVisible(visible: Boolean) {
		_settingsVisible.value = visible

		// Make sure presentation is stopped when settings are shown
		// but keep the _presentationActive state
		if (visible) {
			presentationJob?.cancel()
			presentationJob = null
		} else {
			restartPresentation()
		}
	}
}
