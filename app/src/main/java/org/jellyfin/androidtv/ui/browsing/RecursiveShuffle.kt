package org.jellyfin.androidtv.ui.browsing

import android.view.Gravity
import android.view.View
import android.widget.PopupMenu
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
import org.jellyfin.androidtv.data.repository.ItemRepository
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.androidtv.ui.playback.PlaybackLauncher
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
 * Most videos or songs queued by one recursive shuffle. The server returns them in one random
 * order, so the queue has no repeats.
 */
private const val SHUFFLE_QUEUE_LIMIT = 300

/**
 * Items whose full details are loaded per request when building a video or song queue.
 */
private const val SHUFFLE_DETAILS_BATCH_SIZE = 25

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
 * What a recursive shuffle found below a folder. For subfolders every ID is known; for whole
 * libraries photos are only counted and songs are picked when chosen, because the server
 * answers those searches quickly there.
 */
private class ShuffleContents(
	val photoCount: Int,
	val photoIds: List<UUID>?,
	val videoIds: List<UUID>,
	val songCount: Int,
	val songIds: List<UUID>?,
)

private enum class ShuffleKind { PHOTOS, VIDEOS, SONGS }

/**
 * Play everything in [folder] and all of its subfolders in shuffled order.
 *
 * Looks for photos, videos and songs below the folder. When it finds one kind it plays it right
 * away (a slideshow for photos, a queue for videos or songs); when it finds several it asks
 * which to play, with a menu next to [anchor].
 */
fun Fragment.startRecursiveShuffle(folder: BaseItemDto, anchor: View) {
	val folderId = folder.id
	// The server answers searches through a whole library quickly, but searches inside a
	// subfolder can take minutes, so subfolders are walked one folder at a time instead.
	val isLibrary = folder.type == BaseItemKind.COLLECTION_FOLDER || folder.type == BaseItemKind.USER_VIEW
	val context = requireContext()
	val api = getShuffleApi()

	Toast.makeText(context, R.string.msg_recursive_shuffle_loading, Toast.LENGTH_SHORT).show()

	viewLifecycleOwner.lifecycleScope.launch {
		runCatching {
			if (isLibrary) searchLibrary(api, folderId)
			else walkFolders(api, folderId)
		}.onFailure { err ->
			Timber.e(err, "Unable to search folder for recursive shuffle")
			viewLifecycleOwner.lifecycle.withStarted { showShuffleError(R.string.msg_recursive_shuffle_count_failed, err) }
		}.onSuccess { contents ->
			val counts = mapOf(
				ShuffleKind.PHOTOS to contents.photoCount,
				ShuffleKind.VIDEOS to contents.videoIds.size,
				ShuffleKind.SONGS to contents.songCount,
			).filterValues { it > 0 }
			Timber.i("Recursive shuffle of $folderId found $counts")

			// Navigating while the app is in the background crashes, so wait until it is on screen
			viewLifecycleOwner.lifecycle.withStarted {
				when (counts.size) {
					0 -> Toast.makeText(context, R.string.msg_no_playable_items, Toast.LENGTH_LONG).show()
					1 -> playShuffle(api, folderId, contents, counts.keys.first())
					else -> {
						val menu = PopupMenu(context, anchor, Gravity.END)
						counts.forEach { (kind, count) ->
							val label = when (kind) {
								ShuffleKind.PHOTOS -> R.string.lbl_recursive_shuffle_photos
								ShuffleKind.VIDEOS -> R.string.lbl_recursive_shuffle_videos
								ShuffleKind.SONGS -> R.string.lbl_recursive_shuffle_songs
							}
							menu.menu.add(0, kind.ordinal, kind.ordinal, context.getString(label, count))
						}
						menu.setOnMenuItemClickListener { item ->
							playShuffle(api, folderId, contents, ShuffleKind.entries[item.itemId])
							true
						}
						menu.show()
					}
				}
			}
		}
	}
}

private fun Fragment.playShuffle(api: ApiClient, folderId: UUID, contents: ShuffleContents, kind: ShuffleKind) {
	val context = context ?: return
	val navigationRepository by inject<NavigationRepository>()
	val playbackLauncher by inject<PlaybackLauncher>()

	if (kind == ShuffleKind.PHOTOS) {
		if (contents.photoIds != null) {
			PendingPhotoShuffle.ids = contents.photoIds.shuffled()
			navigationRepository.navigate(Destinations.photoPlayerShuffledIds())
		} else {
			navigationRepository.navigate(Destinations.photoPlayerRecursiveShuffle(folderId, contents.photoCount))
		}
		return
	}

	viewLifecycleOwner.lifecycleScope.launch {
		runCatching {
			val ids = when (kind) {
				ShuffleKind.VIDEOS -> contents.videoIds.shuffled().take(SHUFFLE_QUEUE_LIMIT)
				else -> contents.songIds?.shuffled()?.take(SHUFFLE_QUEUE_LIMIT)
					?: randomIds(api, folderId, itemType = BaseItemKind.AUDIO)
			}
			loadDetails(api, ids)
		}.onFailure { err ->
			Timber.e(err, "Unable to load media for recursive shuffle")
			viewLifecycleOwner.lifecycle.withStarted { showShuffleError(R.string.msg_recursive_shuffle_load_failed, err) }
		}.onSuccess { items ->
			viewLifecycleOwner.lifecycle.withStarted {
				if (items.isEmpty()) Toast.makeText(context, R.string.msg_no_playable_items, Toast.LENGTH_LONG).show()
				else playbackLauncher.launch(context, items)
			}
		}
	}
}

/**
 * Search a whole library with the server's recursive queries, which are fast at library level.
 */
private suspend fun searchLibrary(api: ApiClient, libraryId: UUID) = coroutineScope {
	val photos = async { count(api, libraryId, BaseItemKind.PHOTO) }
	val songs = async { count(api, libraryId, BaseItemKind.AUDIO) }
	val videoIds = async { randomIds(api, libraryId, mediaType = MediaType.VIDEO) }
	ShuffleContents(
		photoCount = photos.await(),
		photoIds = null,
		videoIds = videoIds.await(),
		songCount = songs.await(),
		songIds = null,
	)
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
 * Find every photo, video and song in [folderId] and all of its subfolders by listing one folder
 * at a time.
 *
 * Recursive searches below a subfolder take the server minutes on large servers, even for a
 * folder of under 100 items. Listing a single folder's direct contents is answered from the
 * server's memory and is fast. Only IDs are kept (16 bytes each), never full item details.
 */
private suspend fun walkFolders(
	api: ApiClient,
	folderId: UUID,
): ShuffleContents = coroutineScope {
	val permits = Semaphore(SHUFFLE_PARALLEL_FOLDERS)
	val photos = mutableListOf<UUID>()
	val videos = mutableListOf<UUID>()
	val songs = mutableListOf<UUID>()
	var pending = listOf(folderId)
	var opened = 0

	while (pending.isNotEmpty() && opened < SHUFFLE_MAX_FOLDERS) {
		val level = pending.take(SHUFFLE_MAX_FOLDERS - opened)
		opened += level.size

		val results = level.map { id ->
			async(Dispatchers.IO) { permits.withPermit { listFolder(api, id) } }
		}.awaitAll()

		pending = results.flatMap { it.first }
		results.forEach { (_, media) ->
			media.forEach { item ->
				when (item.mediaType) {
					MediaType.PHOTO -> photos += item.id
					MediaType.VIDEO -> videos += item.id
					MediaType.AUDIO -> songs += item.id
					else -> Unit
				}
			}
		}
	}

	ShuffleContents(
		photoCount = photos.size,
		photoIds = photos,
		videoIds = videos,
		songCount = songs.size,
		songIds = songs,
	)
}

/**
 * The direct subfolders of [folderId] (IDs) and its direct photos, videos and songs.
 */
private suspend fun listFolder(api: ApiClient, folderId: UUID): Pair<List<UUID>, List<BaseItemDto>> {
	val folders = api.itemsApi.getItems(
		parentId = folderId,
		recursive = false,
		filters = setOf(ItemFilter.IS_FOLDER),
		enableImages = false,
		enableUserData = false,
		enableTotalRecordCount = false,
	).content.items.map { it.id }

	val media = mutableListOf<BaseItemDto>()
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
		).content.items
		media += page
	} while (page.size == SHUFFLE_PAGE_SIZE)

	return folders to media
}

/**
 * Number of items of [itemType] in [folderId] and all of its subfolders.
 */
private suspend fun count(
	api: ApiClient,
	folderId: UUID,
	itemType: BaseItemKind,
): Int = withContext(Dispatchers.IO) {
	api.itemsApi.getItems(
		parentId = folderId,
		recursive = true,
		includeItemTypes = setOf(itemType),
		filters = setOf(ItemFilter.IS_NOT_FOLDER),
		limit = 1,
		enableImages = false,
		enableUserData = false,
		enableTotalRecordCount = true,
	).content.totalRecordCount
}

/**
 * IDs of up to [SHUFFLE_QUEUE_LIMIT] random items in [folderId] and all of its subfolders,
 * without repeats. Only IDs are requested so the server has as little as possible to prepare.
 */
private suspend fun randomIds(
	api: ApiClient,
	folderId: UUID,
	itemType: BaseItemKind? = null,
	mediaType: MediaType? = null,
): List<UUID> = withContext(Dispatchers.IO) {
	api.itemsApi.getItems(
		parentId = folderId,
		recursive = true,
		includeItemTypes = itemType?.let { setOf(it) },
		mediaTypes = mediaType?.let { setOf(it) },
		filters = setOf(ItemFilter.IS_NOT_FOLDER),
		sortBy = listOf(ItemSortBy.RANDOM),
		limit = SHUFFLE_QUEUE_LIMIT,
		enableImages = false,
		enableUserData = false,
		enableTotalRecordCount = false,
	).content.items.map { it.id }
}

/**
 * Load full details for [ids] in small batches, keeping their order.
 *
 * Full details (media sources, streams, chapters) of hundreds of items in one request can take
 * the server a long time. A batch that fails is skipped instead of failing the whole queue.
 */
private suspend fun loadDetails(
	api: ApiClient,
	ids: List<UUID>,
): List<BaseItemDto> = withContext(Dispatchers.IO) {
	var lastError: Throwable? = null
	val items = ids.chunked(SHUFFLE_DETAILS_BATCH_SIZE).flatMap { batch ->
		runCatching {
			val byId = api.itemsApi.getItems(
				ids = batch,
				fields = ItemRepository.itemFields,
				enableTotalRecordCount = false,
			).content.items.associateBy { it.id }
			// Keep the shuffled order; the server does not promise to follow the ids parameter
			batch.mapNotNull { byId[it] }
		}.onFailure { err ->
			Timber.w(err, "Skipping a batch of ${batch.size} items in recursive shuffle")
			lastError = err
		}.getOrDefault(emptyList())
	}

	// Every batch failed: report why instead of saying there is nothing to play
	if (items.isEmpty() && ids.isNotEmpty()) throw lastError ?: IllegalStateException("No items loaded")
	items
}

private fun Fragment.showShuffleError(@StringRes message: Int, err: Throwable) {
	val context = context ?: return
	val reason = err.message?.take(120) ?: err.javaClass.simpleName
	Toast.makeText(context, context.getString(message, reason), Toast.LENGTH_LONG).show()
}
