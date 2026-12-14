package org.jellyfin.androidtv.ui.browsing

import android.widget.Toast
import androidx.annotation.StringRes
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.androidtv.ui.player.photo.PendingPhotoShuffle
import org.jellyfin.sdk.Jellyfin
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.HttpClientOptions
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFilter
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.MediaType
import org.koin.android.ext.android.get
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.UUID
import kotlin.time.Duration.Companion.minutes

/**
 * Searching a large folder tree for videos can take the server longer than the app's usual
 * 30 second limit, so shuffle queries get their own, more patient, API client.
 */
private val SHUFFLE_TIMEOUT = 3.minutes

private var shuffleApiCache: Pair<List<String?>, ApiClient>? = null

private fun Fragment.getShuffleApi(): ApiClient {
	val api = get<ApiClient>()
	val key = listOf(api.baseUrl, api.accessToken)
	shuffleApiCache?.let { (cachedKey, cachedApi) -> if (cachedKey == key) return cachedApi }

	val shuffleApi = get<Jellyfin>().createApi(
		baseUrl = api.baseUrl,
		accessToken = api.accessToken,
		clientInfo = api.clientInfo,
		deviceInfo = api.deviceInfo,
		httpClientOptions = get<HttpClientOptions>().copy(
			requestTimeout = SHUFFLE_TIMEOUT,
			socketTimeout = SHUFFLE_TIMEOUT,
		),
	)
	shuffleApiCache = key to shuffleApi
	return shuffleApi
}

/**
 * Play everything in [folder] and all of its subfolders, photos, videos and songs mixed together,
 * in one shuffled run without repeats. The photo player shows photos for the slideshow delay and
 * plays videos and songs through.
 */
fun Fragment.startRecursiveShuffle(folder: BaseItemDto) {
	val folderId = folder.id
	// The server answers searches through a whole library quickly, but searches inside a
	// subfolder can take minutes, so subfolders are walked one folder at a time instead.
	val isLibrary = folder.type == BaseItemKind.COLLECTION_FOLDER || folder.type == BaseItemKind.USER_VIEW
	val navigationRepository by inject<NavigationRepository>()
	val context = requireContext()
	val api = getShuffleApi()

	Toast.makeText(context, R.string.msg_recursive_shuffle_loading, Toast.LENGTH_SHORT).show()

	viewLifecycleOwner.lifecycleScope.launch {
		runCatching {
			if (isLibrary) {
				// Only counted here; the player asks for one item at a time
				coroutineScope {
					val photos = async { count(api, folderId, itemType = BaseItemKind.PHOTO) }
					val videos = async { count(api, folderId, mediaType = MediaType.VIDEO) }
					val songs = async { count(api, folderId, itemType = BaseItemKind.AUDIO) }
					Triple(photos.await(), videos.await(), songs.await())
				}.let { (photos, videos, songs) ->
					Timber.i("Recursive shuffle of library $folderId found $photos photos, $videos videos, $songs songs")
					if (photos + videos + songs == 0) null
					else Destinations.photoPlayerLibraryShuffle(folderId, photos, videos, songs)
				}
			} else {
				val ids = walkFolders(api, folderId)
				Timber.i("Recursive shuffle of folder $folderId found ${ids.size} items")
				if (ids.isEmpty()) null
				else {
					PendingPhotoShuffle.ids = ids.shuffled()
					Destinations.photoPlayerShuffledIds()
				}
			}
		}.onFailure { err ->
			Timber.e(err, "Unable to search folder for recursive shuffle")
			viewLifecycleOwner.lifecycle.withStarted { showShuffleError(R.string.msg_recursive_shuffle_count_failed, err) }
		}.onSuccess { destination ->
			// Navigating while the app is in the background crashes, so wait until it is on screen
			viewLifecycleOwner.lifecycle.withStarted {
				if (destination == null) Toast.makeText(context, R.string.msg_no_playable_items, Toast.LENGTH_LONG).show()
				else navigationRepository.navigate(destination)
			}
		}
	}
}

/**
 * Most subfolders opened when walking a folder tree, to bound the number of requests.
 */
private const val SHUFFLE_MAX_FOLDERS = 5000

/**
 * Folders listed at the same time when walking a folder tree.
 */
private const val SHUFFLE_PARALLEL_FOLDERS = 4

/**
 * Items listed per request when reading one folder's contents.
 */
private const val SHUFFLE_PAGE_SIZE = 2000

/**
 * IDs of every photo, video and song in [folderId] and all of its subfolders by listing one folder
 * at a time.
 *
 * Recursive searches below a subfolder take the server minutes on large servers, even for a
 * folder of under 100 items. Listing a single folder's direct contents is answered from the
 * server's memory and is fast. Only IDs are kept (16 bytes each), never full item details.
 */
private suspend fun walkFolders(
	api: ApiClient,
	folderId: UUID,
): List<UUID> = coroutineScope {
	val permits = Semaphore(SHUFFLE_PARALLEL_FOLDERS)
	val found = mutableListOf<UUID>()
	var pending = listOf(folderId)
	var opened = 0

	while (pending.isNotEmpty() && opened < SHUFFLE_MAX_FOLDERS) {
		val level = pending.take(SHUFFLE_MAX_FOLDERS - opened)
		opened += level.size

		val results = level.map { id ->
			async(Dispatchers.IO) { permits.withPermit { listFolder(api, id) } }
		}.awaitAll()

		pending = results.flatMap { it.first }
		results.forEach { (_, media) -> found += media }
	}

	found
}

/**
 * IDs of the direct subfolders of [folderId] and of its direct photos, videos and songs.
 */
private suspend fun listFolder(api: ApiClient, folderId: UUID): Pair<List<UUID>, List<UUID>> {
	val folders = api.itemsApi.getItems(
		parentId = folderId,
		recursive = false,
		filters = setOf(ItemFilter.IS_FOLDER),
		enableImages = false,
		enableUserData = false,
		enableTotalRecordCount = false,
	).content.items.map { it.id }

	val media = mutableListOf<UUID>()
	do {
		val page = api.itemsApi.getItems(
			parentId = folderId,
			recursive = false,
			mediaTypes = setOf(MediaType.PHOTO, MediaType.VIDEO, MediaType.AUDIO),
			filters = setOf(ItemFilter.IS_NOT_FOLDER),
			sortBy = listOf(ItemSortBy.SORT_NAME),
			startIndex = media.size,
			limit = SHUFFLE_PAGE_SIZE,
			enableImages = false,
			enableUserData = false,
			enableTotalRecordCount = false,
		).content.items.map { it.id }
		media += page
	} while (page.size == SHUFFLE_PAGE_SIZE)

	return folders to media
}

/**
 * Number of items of [itemType] or [mediaType] in [folderId] and all of its subfolders.
 */
private suspend fun count(
	api: ApiClient,
	folderId: UUID,
	itemType: BaseItemKind? = null,
	mediaType: MediaType? = null,
): Int = withContext(Dispatchers.IO) {
	api.itemsApi.getItems(
		parentId = folderId,
		recursive = true,
		includeItemTypes = itemType?.let { setOf(it) },
		mediaTypes = mediaType?.let { setOf(it) },
		filters = setOf(ItemFilter.IS_NOT_FOLDER),
		limit = 1,
		enableImages = false,
		enableUserData = false,
		enableTotalRecordCount = true,
	).content.totalRecordCount
}

private fun Fragment.showShuffleError(@StringRes message: Int, err: Throwable) {
	val context = context ?: return
	val reason = err.message?.take(120) ?: err.javaClass.simpleName
	Toast.makeText(context, context.getString(message, reason), Toast.LENGTH_LONG).show()
}
