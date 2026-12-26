package org.jellyfin.androidtv.ui.player.photo

import android.content.Context
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.preference.UserPreferences
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import java.util.UUID
import org.jellyfin.sdk.model.extensions.ticks
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import timber.log.Timber

class PhotoPlayerViewModel(
	private val api: ApiClient,
	private val userPreferences: UserPreferences,
	private val navigationRepository: NavigationRepository,
) : ViewModel() {
	private var album: PhotoAlbum = ListPhotoAlbum(emptyList())
	private var albumIndex = -1
	private var navigationJob: Job? = null

	private val _currentItem = MutableStateFlow<BaseItemDto?>(null)
	val currentItem = _currentItem.asStateFlow()

	/** The items that are most likely shown next, nearest first, so their pictures can be loaded early. */
	private val _nextItems = MutableStateFlow<List<BaseItemDto>>(emptyList())
	val nextItems = _nextItems.asStateFlow()
	private var nextItemsJob: Job? = null

	private val _settingsVisible = MutableStateFlow(false)
	val settingsVisible = _settingsVisible.asStateFlow()

	/**
	 * Show the photo [id] and step through the other photos and the videos in its folder, sorted by [sortBy] and
	 * [sortOrder] or, when given, in the order of the grid it was opened from.
	 */
	suspend fun loadItem(id: UUID, sortBy: Collection<ItemSortBy>, sortOrder: SortOrder, gridOrder: GridPhotoOrder? = null) {
		// Load requested item
		val itemResponse = withContext(Dispatchers.IO) {
			api.userLibraryApi.getItem(itemId = id).content
		}
		_currentItem.value = itemResponse

		val items = gridOrder?.let { loadGridItems(it) }?.takeIf { items -> items.any { it.id == id } }
			?: withContext(Dispatchers.IO) {
				api.itemsApi.getItems(
					parentId = itemResponse.parentId,
					includeItemTypes = photoPlayerFolderItemTypes,
					fields = photoPlayerItemFields,
					sortBy = sortBy,
					sortOrder = listOf(sortOrder),
				).content.items
			}
		album = ListPhotoAlbum(items)
		albumIndex = items.indexOfFirst { it.id == id }

		// In some rare cases the album of the image might be empty when the
		// files are considered invalid by the server
		if (album.size == 0) {
			album = ListPhotoAlbum(listOf(itemResponse))
			albumIndex = 0
		}

		prepareNext(1)
	}

	private suspend fun loadGridItems(gridOrder: GridPhotoOrder) = withContext(Dispatchers.IO) {
		val items = api.itemsApi.getItems(
			gridOrder.query.copy(
				includeItemTypes = photoPlayerFolderItemTypes,
				fields = photoPlayerItemFields,
				sortBy = setOf(ItemSortBy.SORT_NAME),
				sortOrder = null,
			)
		).content.items

		gridOrder.sort(items)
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
		_currentItem.value = firstAvailable(0, 1)
		prepareNext(1)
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
		if (item != null) {
			_finishedClip.value = null
			_currentItem.value = item
			// Coming back to a paused video later plays it again
			_pausedClip.value = null
		}

		// Get the photo after this one ready while this one is on screen
		prepareNext(step)
	}

	/**
	 * Load the items that follow the current one when moving by [step], so the screen can load their pictures.
	 */
	private fun prepareNext(step: Int) {
		nextItemsJob?.cancel()

		// The screen loads the current picture itself
		val currentId = _currentItem.value?.id
		_nextItems.value = _nextItems.value.filter { it.id != currentId }

		val indexes = upcomingIndexes(albumIndex, step, album.size, PHOTO_PRELOAD_COUNT)
		nextItemsJob = viewModelScope.launch {
			val items = mutableListOf<BaseItemDto>()
			try {
				for (index in indexes) {
					items += album.get(index) ?: continue
					_nextItems.value = items.toList()
				}
			} catch (err: CancellationException) {
				throw err
			} catch (err: Exception) {
				// Not a problem yet, they are requested again when they should be shown
				Timber.w(err, "Unable to load the next items early")
			}
			_nextItems.value = items.toList()
		}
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

	// Videos and songs

	private val _finishedClip = MutableStateFlow<UUID?>(null)

	/** Called by the player when the video or song [id] ended or could not be played. */
	fun onClipFinished(id: UUID) {
		_finishedClip.value = id
	}

	// Presentation

	private var presentationJob: Job? = null
	private val _presentationActive = MutableStateFlow(false)
	val presentationActive = _presentationActive.asStateFlow()

	/** The video or song that was paused. Any other one starts playing as soon as it is shown. */
	private val _pausedClip = MutableStateFlow<UUID?>(null)
	val pausedClip = _pausedClip.asStateFlow()

	/** Whether the slideshow runs or, while stepping through a folder by hand, a video or song plays. */
	val playing = combine(presentationActive, currentItem, pausedClip, _finishedClip) { active, item, paused, finished ->
		isPhotoPlayerPlaying(active, item, paused, finished)
	}.stateIn(viewModelScope, SharingStarted.Eagerly, false)

	fun createPresentationJob() = viewModelScope.launch {
		val photoPlayerPresentationDelay = userPreferences[UserPreferences.photoPlayerPresentationDelay].milliseconds

		while (isActive) {
			val item = currentItem.value
			if (item != null && item.isClip) {
				// Play videos and songs to the end (or skip them if they fail), with a safety limit
				// in case the player never reports back
				val limit = item.runTimeTicks?.ticks?.plus(30.seconds) ?: 15.minutes
				withTimeoutOrNull(limit) { _finishedClip.first { it == item.id } }
			} else {
				delay(photoPlayerPresentationDelay)
			}
			move(1)
		}
	}

	fun startPresentation() {
		_pausedClip.value = null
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
		_pausedClip.value = currentItem.value?.takeIf { it.isClip }?.id
		if (!presentationActive.value) return

		presentationJob?.cancel()
		presentationJob = null
		_presentationActive.value = false
	}

	fun togglePresentation() {
		if (playing.value) stopPresentation()
		else startPresentation()
	}

	// Folder button

	private var folderJob: Job? = null

	/**
	 * Pause the slideshow and open the folder that holds the current item. Back returns to the paused slideshow.
	 *
	 * Runs in the view model, not in the controls, so it keeps going when the controls hide themselves.
	 */
	fun openContainingFolder(context: Context) {
		val item = currentItem.value ?: return
		if (folderJob?.isActive == true) return

		val appContext = context.applicationContext
		stopPresentation()
		var folderName: String? = null
		FolderOpeningNotice.start(appContext) { folderName }
		folderJob = viewModelScope.launch {
			try {
				val folder = getContainingFolder(api, item)
				folderName = folder.name
				navigationRepository.navigate(folder.destination)
			} catch (err: CancellationException) {
				FolderOpeningNotice.finished()
				throw err
			} catch (err: Exception) {
				FolderOpeningNotice.finished()
				Timber.e(err, "Unable to open the folder of ${item.id}")
				Toast.makeText(
					appContext,
					appContext.getString(R.string.msg_open_containing_folder_failed, err.message ?: err.javaClass.simpleName),
					Toast.LENGTH_LONG,
				).show()
			}
		}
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
