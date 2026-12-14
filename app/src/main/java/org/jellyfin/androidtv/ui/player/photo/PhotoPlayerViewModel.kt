package org.jellyfin.androidtv.ui.player.photo

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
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
import org.jellyfin.sdk.model.api.SortOrder
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds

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
	 * Load every photo in the library [parentId], shuffled. [count] is the number of photos the
	 * caller found there.
	 */
	suspend fun loadRecursiveShuffle(parentId: UUID, count: Int) =
		startAlbum(RecursiveShufflePhotoAlbum(api, parentId, count, viewModelScope))

	/**
	 * Show the photos [ids] in the given order.
	 */
	suspend fun loadShuffledIds(ids: List<UUID>) = startAlbum(IdListPhotoAlbum(api, ids, viewModelScope))

	private suspend fun startAlbum(newAlbum: PhotoAlbum) {
		album = newAlbum
		albumIndex = 0
		_currentItem.value = firstAvailable(0, 1)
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
		if (item != null) _currentItem.value = item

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

	// Presentation

	private var presentationJob: Job? = null
	private val _presentationActive = MutableStateFlow(false)
	val presentationActive = _presentationActive.asStateFlow()

	fun createPresentationJob() = viewModelScope.launch {
		val photoPlayerPresentationDelay = userPreferences[UserPreferences.photoPlayerPresentationDelay].milliseconds

		while (isActive) {
			delay(photoPlayerPresentationDelay)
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
