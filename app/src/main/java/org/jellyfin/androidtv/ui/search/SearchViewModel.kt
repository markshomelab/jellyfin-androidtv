package org.jellyfin.androidtv.ui.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.ui.player.photo.isLibraryRoot
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.exception.TimeoutException
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What can be found in a folder. */
private val folderSearchGroups = mapOf(
	R.string.lbl_folders to setOf(BaseItemKind.FOLDER, BaseItemKind.PHOTO_ALBUM),
	R.string.photos to setOf(BaseItemKind.PHOTO),
	R.string.lbl_videos to setOf(BaseItemKind.VIDEO),
	R.string.lbl_movies to setOf(BaseItemKind.MOVIE),
	R.string.lbl_series to setOf(BaseItemKind.SERIES),
	R.string.lbl_episodes to setOf(BaseItemKind.EPISODE),
	R.string.lbl_artists to setOf(BaseItemKind.MUSIC_ARTIST),
	R.string.lbl_albums to setOf(BaseItemKind.MUSIC_ALBUM),
	R.string.lbl_songs to setOf(BaseItemKind.AUDIO),
)

class SearchViewModel(
	private val searchRepository: SearchRepository,
	private val folderSearchLimit: Int = FOLDER_SEARCH_LIMIT,
) : ViewModel() {
	companion object {
		private val debounceDuration = 600.milliseconds

		private val groups = mapOf(
			R.string.lbl_movies to setOf(BaseItemKind.MOVIE),
			R.string.lbl_series to setOf(BaseItemKind.SERIES),
			R.string.lbl_episodes to setOf(BaseItemKind.EPISODE),
			R.string.lbl_videos to setOf(BaseItemKind.VIDEO),
			R.string.lbl_programs to setOf(BaseItemKind.LIVE_TV_PROGRAM),
			R.string.channels to setOf(BaseItemKind.LIVE_TV_CHANNEL),
			R.string.lbl_playlists to setOf(BaseItemKind.PLAYLIST),
			R.string.lbl_artists to setOf(BaseItemKind.MUSIC_ARTIST),
			R.string.lbl_albums to setOf(BaseItemKind.MUSIC_ALBUM),
			R.string.lbl_songs to setOf(BaseItemKind.AUDIO),
			R.string.photo_albums to setOf(BaseItemKind.PHOTO_ALBUM),
			R.string.photos to setOf(BaseItemKind.PHOTO),
			R.string.lbl_collections to setOf(BaseItemKind.BOX_SET),
			R.string.lbl_people to setOf(BaseItemKind.PERSON),
		)

		/** Most results per group in a folder. */
		const val FOLDER_SEARCH_LIMIT = 500

		/** The same for devices with little memory. */
		const val FOLDER_SEARCH_LIMIT_LOW_RAM = 200

		/** Results loaded at once, so the first ones do not wait for all others. */
		private const val FOLDER_SEARCH_PAGE_SIZE = 100

		/** Kinds searched at the same time in a library. */
		private const val PARALLEL_LIBRARY_SEARCHES = 2

		/** How often results are added while the folders are still being read. */
		private val FOLDER_SEARCH_INTERVAL = 1.seconds
	}

	private var searchJob: Job? = null

	private var previousQuery: String? = null

	private val _searchResultsFlow = MutableStateFlow<Collection<SearchResultGroup>>(emptyList())
	val searchResultsFlow = _searchResultsFlow.asStateFlow()

	fun searchImmediately(query: String) = searchDebounced(query, 0.milliseconds)

	fun searchDebounced(query: String, debounce: Duration = debounceDuration): Boolean {
		val trimmed = query.trim()
		if (trimmed == previousQuery) return false
		previousQuery = trimmed

		searchJob?.cancel()

		if (trimmed.isBlank()) {
			_searchResultsFlow.value = emptyList()
			_folderSearchStatus.value = null
			return true
		}

		val folder = folder
		if (folder != null) {
			searchJob = viewModelScope.launch {
				delay(debounce)
				if (folder.isLibraryRoot) searchLibrary(folder, trimmed)
				else searchFolder(folder, trimmed)
			}
			return true
		}

		searchJob = viewModelScope.launch {
			delay(debounce)

			_searchResultsFlow.value = groups.map { (stringRes, itemKinds) ->
				async {
					val result = searchRepository.search(trimmed, itemKinds)
					val items = result.getOrNull().orEmpty()

					SearchResultGroup(stringRes, items)
				}
			}.awaitAll()
		}

		return true
	}

	// Search in a folder

	private var folder: BaseItemDto? = null
	private var folderIndex: FolderSearchIndex? = null

	private val _folderSearchStatus = MutableStateFlow<FolderSearchStatus?>(null)
	val folderSearchStatus = _folderSearchStatus.asStateFlow()

	/**
	 * Search only in [newFolder] and its subfolders from now on.
	 */
	fun setFolder(newFolder: BaseItemDto) {
		if (folder?.id == newFolder.id) return
		folder = newFolder

		// Reading the folders takes a while when there are many, so it starts before anything is typed
		if (!newFolder.isLibraryRoot) startIndex(newFolder)
	}

	private fun startIndex(folder: BaseItemDto) = FolderSearchIndex(list = searchRepository::listFolder).also { index ->
		folderIndex = index
		viewModelScope.launch { index.build(folder.id, folder.name.orEmpty()) }
	}

	/**
	 * The server answers searches in a whole library a lot quicker than below other folders, but every group is a search
	 * of its own that can take a while. Groups are shown as soon as they are there.
	 */
	private suspend fun searchLibrary(library: BaseItemDto, query: String) = coroutineScope {
		_folderSearchStatus.value = FolderSearchStatus.Searching(0)

		val permits = Semaphore(PARALLEL_LIBRARY_SEARCHES)
		val results = mutableMapOf<Int, List<BaseItemDto>>()
		var cutOff = false
		fun found() = folderSearchGroups.keys.map { SearchResultGroup(it, results[it].orEmpty()) }

		val errors = librarySearchGroups(library.collectionType).map { (stringRes, itemKinds) ->
			async {
				val result = permits.withPermit {
					tryTwice { searchRepository.searchLibrary(library.id, query, itemKinds, folderSearchLimit + 1) }
				}
				// One more than shown was requested, to know whether there are more
				val items = result.getOrNull().orEmpty()
				if (items.size > folderSearchLimit) cutOff = true
				if (items.isNotEmpty()) {
					results[stringRes] = items.take(folderSearchLimit)
					_searchResultsFlow.value = found()
				}
				result.exceptionOrNull()
			}
		}.awaitAll().filterNotNull()

		_searchResultsFlow.value = found()
		_folderSearchStatus.value = finishedStatus(found(), cutOff, errors.size, errors.lastOrNull())
	}

	/** Run [request] again when it fails, but not after a timeout: that already took minutes. */
	private suspend fun <T> tryTwice(request: suspend () -> Result<T>): Result<T> {
		val result = request()
		if (result.isSuccess || result.exceptionOrNull() is TimeoutException) return result
		delay(FOLDER_SEARCH_INTERVAL)
		return request()
	}

	/**
	 * The server can take minutes to search below a folder that is not a library. The app reads the names in all of its
	 * folders once instead and searches those itself. Results are added while the folders are still being read.
	 */
	private suspend fun searchFolder(folder: BaseItemDto, query: String) {
		val index = folderIndex ?: startIndex(folder)
		// Try again what could not be read for an earlier search
		if (index.reopen()) viewModelScope.launch { index.retryFailed() }

		val matches = FolderSearchMatches(query, folderSearchGroups, folderSearchLimit)
		val details = mutableMapOf<UUID, BaseItemDto>()
		// Also holds items that no longer exist, they have no details
		val requested = mutableSetOf<UUID>()
		var position = 0
		var first = true

		while (true) {
			// Read before the entries, so nothing is missed when it finishes in between
			val progress = index.progress.value
			val entries = index.entriesFrom(position)
			position += entries.size
			withContext(Dispatchers.Default) { matches.add(entries) }

			// One kind at a time, because each kind needs different details
			val missing = matches.ids.mapValues { (_, ids) -> ids.filterNot { it in requested } }.filterValues { it.isNotEmpty() }
			val group = missing.keys.firstOrNull()
			val page = missing[group].orEmpty().take(FOLDER_SEARCH_PAGE_SIZE)
			val loaded = if (page.isEmpty()) Result.success(emptyList()) else tryTwice { searchRepository.getItems(page, folderSearchGroups[group].orEmpty()) }
			loaded.onSuccess { items ->
				requested += page
				items.associateByTo(details) { it.id }
			}

			val found = matches.ids.map { (stringRes, ids) -> SearchResultGroup(stringRes, ids.mapNotNull { details[it] }) }
			if (first || loaded.getOrNull()?.isNotEmpty() == true) _searchResultsFlow.value = found
			first = false

			// Load the rest first
			if (loaded.isSuccess && missing.values.sumOf { it.size } > page.size) continue

			if (progress.finished) {
				_folderSearchStatus.value = finishedStatus(
					found = found,
					cutOff = matches.cutOff,
					failed = progress.failed + if (loaded.isFailure) 1 else 0,
					error = progress.error ?: loaded.exceptionOrNull(),
					folderName = progress.failedFolder,
				)
				return
			}
			_folderSearchStatus.value = FolderSearchStatus.Searching(progress.folders)
			delay(FOLDER_SEARCH_INTERVAL)
		}
	}

	private fun finishedStatus(
		found: List<SearchResultGroup>,
		cutOff: Boolean,
		failed: Int,
		error: Throwable?,
		folderName: String? = null,
	) = when {
		error != null -> FolderSearchStatus.Incomplete(failed, describe(error), folderName)
		cutOff -> FolderSearchStatus.CutOff(folderSearchLimit)
		found.all { it.items.isEmpty() } -> FolderSearchStatus.NothingFound
		else -> null
	}

	/** A short technical reason, so a problem can be recognized from the screen. */
	private fun describe(error: Throwable) = when (error) {
		is InvalidStatusException -> "HTTP ${error.status}"
		else -> error.javaClass.simpleName.removeSuffix("Exception")
	}
}

/**
 * What can be found in a library of [type]. Leaves out what such a library does not hold, because every kind is a search of
 * its own through the whole library.
 */
fun librarySearchGroups(type: CollectionType?): Map<Int, Set<BaseItemKind>> {
	val labels = when (type) {
		CollectionType.PHOTOS, CollectionType.HOMEVIDEOS -> setOf(R.string.lbl_folders, R.string.photos, R.string.lbl_videos)
		CollectionType.MOVIES -> setOf(R.string.lbl_folders, R.string.lbl_videos, R.string.lbl_movies)
		CollectionType.TVSHOWS -> setOf(R.string.lbl_folders, R.string.lbl_videos, R.string.lbl_series, R.string.lbl_episodes)
		CollectionType.MUSIC -> setOf(R.string.lbl_folders, R.string.lbl_artists, R.string.lbl_albums, R.string.lbl_songs)
		// Mixed libraries can hold anything
		else -> return folderSearchGroups
	}
	return folderSearchGroups.filterKeys { it in labels }
}
