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
import org.jellyfin.androidtv.data.repository.ItemRepository
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.androidtv.ui.playback.PlaybackLauncher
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
 * Play everything in [folderId] and all of its subfolders in shuffled order.
 *
 * Looks for photos, videos and songs below the folder and plays whichever kind there is most of:
 * a shuffled photo slideshow of every photo, or a shuffled queue of videos or songs.
 */
fun Fragment.startRecursiveShuffle(folder: BaseItemDto) {
	val folderId = folder.id
	// The server answers searches through a whole library quickly, but searches for videos
	// inside a subfolder can take minutes, so subfolders are walked one folder at a time.
	val isLibrary = folder.type == BaseItemKind.COLLECTION_FOLDER || folder.type == BaseItemKind.USER_VIEW
	val navigationRepository by inject<NavigationRepository>()
	val playbackLauncher by inject<PlaybackLauncher>()
	val context = requireContext()
	val api = getShuffleApi()

	Toast.makeText(context, R.string.msg_recursive_shuffle_loading, Toast.LENGTH_SHORT).show()

	viewLifecycleOwner.lifecycleScope.launch {
		runCatching {
			coroutineScope {
				// Photos and songs are counted by item type, which the server answers quickly.
				// Videos are searched by media type, which makes the server merge alternate
				// versions across the whole folder tree: slow in big folders. So instead of
				// counting them first and then picking random ones (two slow searches), pick
				// the random videos straight away and count those.
				val photos = async { count(api, folderId, BaseItemKind.PHOTO) }
				val songs = async { count(api, folderId, BaseItemKind.AUDIO) }
				val videoIds = async {
					if (isLibrary) randomIds(api, folderId, mediaType = MediaType.VIDEO)
					else findVideosInSubfolders(api, folderId).shuffled().take(SHUFFLE_QUEUE_LIMIT)
				}
				Triple(photos.await(), songs.await(), videoIds.await())
			}
		}.onFailure { err ->
			Timber.e(err, "Unable to search folder for recursive shuffle")
			// Wait until the app is on screen again (the TV may have gone to its screensaver)
			viewLifecycleOwner.lifecycle.withStarted { showShuffleError(R.string.msg_recursive_shuffle_count_failed, err) }
		}.onSuccess { (photos, songs, videoIds) ->
			val videos = videoIds.size
			Timber.i("Recursive shuffle of $folderId found $photos photos, $songs songs, $videos+ videos")
			when {
				photos == 0 && videos == 0 && songs == 0 -> viewLifecycleOwner.lifecycle.withStarted {
					Toast.makeText(context, R.string.msg_no_playable_items, Toast.LENGTH_LONG).show()
				}

				// Navigating while the app is in the background crashes, so wait until it is on screen
				photos >= videos && photos >= songs -> viewLifecycleOwner.lifecycle.withStarted {
					navigationRepository.navigate(Destinations.photoPlayerRecursiveShuffle(folderId, photos))
				}

				else -> runCatching {
					val ids = if (videos >= songs) videoIds
					else randomIds(api, folderId, itemType = BaseItemKind.AUDIO)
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
	}
}

/**
 * Most subfolders opened when walking a folder tree for videos, to bound the number of requests.
 */
private const val SHUFFLE_MAX_FOLDERS = 3000

/**
 * Folders listed at the same time when walking a folder tree.
 */
private const val SHUFFLE_PARALLEL_FOLDERS = 4

/**
 * IDs of every video in [folderId] and all of its subfolders, found by listing one folder at a
 * time instead of searching the whole tree.
 *
 * A recursive video search below a subfolder makes the server merge alternate versions across
 * the tree, which took minutes for a folder of under 100 short videos. Listing a single folder's
 * direct contents is answered from the server's memory and takes milliseconds.
 */
private suspend fun findVideosInSubfolders(
	api: ApiClient,
	folderId: UUID,
): List<UUID> = coroutineScope {
	val permits = Semaphore(SHUFFLE_PARALLEL_FOLDERS)
	val videoIds = mutableListOf<UUID>()
	var pending = listOf(folderId)
	var opened = 0

	while (pending.isNotEmpty() && opened < SHUFFLE_MAX_FOLDERS) {
		val level = pending.take(SHUFFLE_MAX_FOLDERS - opened)
		opened += level.size

		val results = level.map { id ->
			async(Dispatchers.IO) { permits.withPermit { listFolder(api, id) } }
		}.awaitAll()

		pending = results.flatMap { it.first }
		results.forEach { videoIds += it.second }
	}

	videoIds
}

/**
 * The direct subfolders and direct videos of [folderId].
 */
private suspend fun listFolder(api: ApiClient, folderId: UUID): Pair<List<UUID>, List<UUID>> {
	val folders = api.itemsApi.getItems(
		parentId = folderId,
		recursive = false,
		filters = setOf(ItemFilter.IS_FOLDER),
		enableImages = false,
		enableUserData = false,
		enableTotalRecordCount = false,
	)
	val videos = api.itemsApi.getItems(
		parentId = folderId,
		recursive = false,
		mediaTypes = setOf(MediaType.VIDEO),
		filters = setOf(ItemFilter.IS_NOT_FOLDER),
		enableImages = false,
		enableUserData = false,
		enableTotalRecordCount = false,
	)
	return folders.content.items.map { it.id } to videos.content.items.map { it.id }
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
