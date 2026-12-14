package org.jellyfin.androidtv.ui.browsing

import android.widget.Toast
import androidx.annotation.StringRes
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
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
fun Fragment.startRecursiveShuffle(folderId: UUID) {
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
				val videoIds = async { randomIds(api, folderId, mediaType = MediaType.VIDEO) }
				Triple(photos.await(), songs.await(), videoIds.await())
			}
		}.onFailure { err ->
			Timber.e(err, "Unable to search folder for recursive shuffle")
			showShuffleError(R.string.msg_recursive_shuffle_count_failed, err)
		}.onSuccess { (photos, songs, videoIds) ->
			val videos = videoIds.size
			Timber.i("Recursive shuffle of $folderId found $photos photos, $songs songs, $videos+ videos")
			when {
				photos == 0 && videos == 0 && songs == 0 ->
					Toast.makeText(context, R.string.msg_no_playable_items, Toast.LENGTH_LONG).show()

				photos >= videos && photos >= songs ->
					navigationRepository.navigate(Destinations.photoPlayerRecursiveShuffle(folderId, photos))

				else -> runCatching {
					val ids = if (videos >= songs) videoIds
					else randomIds(api, folderId, itemType = BaseItemKind.AUDIO)
					loadDetails(api, ids)
				}.onFailure { err ->
					Timber.e(err, "Unable to load media for recursive shuffle")
					showShuffleError(R.string.msg_recursive_shuffle_load_failed, err)
				}.onSuccess { items ->
					if (items.isEmpty()) Toast.makeText(context, R.string.msg_no_playable_items, Toast.LENGTH_LONG).show()
					else playbackLauncher.launch(context, items)
				}
			}
		}
	}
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
