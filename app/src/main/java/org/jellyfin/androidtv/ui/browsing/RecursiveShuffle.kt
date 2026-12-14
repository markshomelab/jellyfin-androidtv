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
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFilter
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.MediaType
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.UUID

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
 * Play everything in [folderId] and all of its subfolders in shuffled order.
 *
 * Counts the photos, videos and songs below the folder and plays whichever kind there is most of:
 * a shuffled photo slideshow of every photo, or a shuffled queue of videos or songs.
 */
fun Fragment.startRecursiveShuffle(folderId: UUID) {
	val api by inject<ApiClient>()
	val navigationRepository by inject<NavigationRepository>()
	val playbackLauncher by inject<PlaybackLauncher>()
	val context = requireContext()

	Toast.makeText(context, R.string.msg_recursive_shuffle_loading, Toast.LENGTH_SHORT).show()

	viewLifecycleOwner.lifecycleScope.launch {
		runCatching {
			suspend fun count(
				includeItemTypes: Set<BaseItemKind>? = null,
				mediaTypes: Set<MediaType>? = null,
			) = withContext(Dispatchers.IO) {
				api.itemsApi.getItems(
					parentId = folderId,
					recursive = true,
					includeItemTypes = includeItemTypes,
					mediaTypes = mediaTypes,
					filters = setOf(ItemFilter.IS_NOT_FOLDER),
					limit = 1,
					enableImages = false,
					enableUserData = false,
					enableTotalRecordCount = true,
				).content.totalRecordCount
			}

			coroutineScope {
				val photos = async { count(includeItemTypes = setOf(BaseItemKind.PHOTO)) }
				val videos = async { count(mediaTypes = setOf(MediaType.VIDEO)) }
				val songs = async { count(mediaTypes = setOf(MediaType.AUDIO)) }
				Triple(photos.await(), videos.await(), songs.await())
			}
		}.onFailure { err ->
			Timber.e(err, "Unable to count media for recursive shuffle")
			showShuffleError(R.string.msg_recursive_shuffle_count_failed, err)
		}.onSuccess { (photos, videos, songs) ->
			Timber.i("Recursive shuffle of $folderId found $photos photos, $videos videos, $songs songs")
			when {
				photos == 0 && videos == 0 && songs == 0 ->
					Toast.makeText(context, R.string.msg_no_playable_items, Toast.LENGTH_LONG).show()

				photos >= videos && photos >= songs ->
					navigationRepository.navigate(Destinations.photoPlayerRecursiveShuffle(folderId, photos))

				else -> runCatching {
					val mediaType = if (videos >= songs) MediaType.VIDEO else MediaType.AUDIO
					loadShuffledQueue(api, folderId, mediaType)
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
 * Pick up to [SHUFFLE_QUEUE_LIMIT] random videos or songs below [folderId], then load their
 * full details in small batches.
 *
 * Asking for full details (media sources, streams, chapters) of hundreds of items in one
 * request can take the server longer than the app's 30 second request timeout, so the random
 * pick only asks for IDs. A batch that still fails is skipped instead of failing the whole queue.
 */
private suspend fun loadShuffledQueue(
	api: ApiClient,
	folderId: UUID,
	mediaType: MediaType,
): List<BaseItemDto> = withContext(Dispatchers.IO) {
	val ids = api.itemsApi.getItems(
		parentId = folderId,
		recursive = true,
		mediaTypes = setOf(mediaType),
		filters = setOf(ItemFilter.IS_NOT_FOLDER),
		sortBy = listOf(ItemSortBy.RANDOM),
		limit = SHUFFLE_QUEUE_LIMIT,
		enableImages = false,
		enableUserData = false,
		enableTotalRecordCount = false,
	).content.items.map { it.id }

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
