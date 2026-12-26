package org.jellyfin.androidtv.ui.player.photo

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.jellyfin.androidtv.data.repository.ItemRepository
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemFilter
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.SortOrder
import java.util.UUID

/**
 * The items the photo player steps through: photos and videos, and in a recursive shuffle also
 * songs. The player plays videos and songs through before moving on.
 */
interface PhotoAlbum {
	val size: Int

	/** Returns the photo at [index], or null when it no longer exists on the server. */
	suspend fun get(index: Int): BaseItemDto?
}

class ListPhotoAlbum(private val items: List<BaseItemDto>) : PhotoAlbum {
	override val size get() = items.size
	override suspend fun get(index: Int) = items.getOrNull(index)
}

/**
 * Hands a shuffled list of photo, video and song IDs from the library grid to the photo player.
 * The list can hold hundreds of thousands of IDs, too many for navigation arguments.
 */
object PendingPhotoShuffle {
	var ids: List<UUID>? = null
}

/**
 * An album that loads one photo at a time from the server, keeps the most recent few and loads
 * ahead on request. Failed requests are forgotten so the next visit retries them.
 */
abstract class OnDemandPhotoAlbum(private val scope: CoroutineScope) : PhotoAlbum {
	companion object {
		private const val CACHE_SIZE = 16
	}

	protected abstract suspend fun fetch(index: Int): BaseItemDto?

	private val cache = object : LinkedHashMap<Int, Deferred<BaseItemDto?>>(CACHE_SIZE, 0.75f, true) {
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Deferred<BaseItemDto?>>) = size > CACHE_SIZE
	}

	private fun load(index: Int): Deferred<BaseItemDto?> = synchronized(cache) {
		cache.getOrPut(index) { scope.async(Dispatchers.IO) { fetch(index) } }
	}

	override suspend fun get(index: Int): BaseItemDto? {
		if (index !in 0 until size) return null

		val request = load(index)
		return try {
			request.await()
		} catch (err: Exception) {
			// Keep the request when it still runs and only the caller stopped waiting
			synchronized(cache) { if (request.isCancelled && cache[index] === request) cache.remove(index) }
			throw err
		}
	}
}

/**
 * Items with known IDs, already in the order to show them.
 */
class IdListPhotoAlbum(
	private val api: ApiClient,
	private val ids: List<UUID>,
	scope: CoroutineScope,
) : OnDemandPhotoAlbum(scope) {
	override val size get() = ids.size

	override suspend fun fetch(index: Int) = api.itemsApi.getItems(
		ids = listOf(ids[index]),
		fields = photoPlayerItemFields,
		enableTotalRecordCount = false,
	).content.items.firstOrNull()
}

/**
 * Every photo, video and song below the library [libraryId], mixed together in an order shuffled
 * once on the device.
 *
 * Libraries can hold hundreds of thousands of items, too many to download as one list. Instead
 * the device shuffles the positions 0 until [size] and asks the server for one item at a time.
 * Positions below [photoCount] are photos, the next [videoCount] are videos and the rest songs;
 * each kind is read from its own query with a fixed (non-random) sort, so the same position
 * always means the same item. Each item therefore plays exactly once per pass, and playback
 * starts after a single small request.
 *
 * Only for whole libraries: the server answers these searches quickly there, but searches below
 * a subfolder can take minutes. Subfolders use [IdListPhotoAlbum] instead.
 */
class LibraryShufflePhotoAlbum(
	private val api: ApiClient,
	private val libraryId: UUID,
	private val photoCount: Int,
	private val videoCount: Int,
	songCount: Int,
	scope: CoroutineScope,
) : OnDemandPhotoAlbum(scope) {
	override val size = photoCount + videoCount + songCount

	private val order = IntArray(size) { it }.apply { shuffle() }

	override suspend fun fetch(index: Int): BaseItemDto? {
		val position = order[index]
		val (offset, itemTypes, mediaTypes) = when {
			position < photoCount -> Triple(position, setOf(BaseItemKind.PHOTO), null)
			position < photoCount + videoCount -> Triple(position - photoCount, null, setOf(MediaType.VIDEO))
			else -> Triple(position - photoCount - videoCount, setOf(BaseItemKind.AUDIO), null)
		}

		return api.itemsApi.getItems(
			parentId = libraryId,
			recursive = true,
			includeItemTypes = itemTypes,
			mediaTypes = mediaTypes,
			filters = setOf(ItemFilter.IS_NOT_FOLDER),
			// A fixed order so the same position always means the same item
			sortBy = listOf(ItemSortBy.SORT_NAME, ItemSortBy.DATE_CREATED),
			sortOrder = listOf(SortOrder.ASCENDING, SortOrder.ASCENDING),
			startIndex = offset,
			limit = 1,
			fields = photoPlayerItemFields,
			enableTotalRecordCount = false,
		).content.items.firstOrNull()
	}
}

/**
 * The usual item details plus the parent (folder) ID, which the folder button needs. The server leaves the parent ID
 * out unless it is asked for.
 */
val photoPlayerItemFields = ItemRepository.itemFields + ItemFields.PARENT_ID

/**
 * What the photo player steps through when a photo is opened from its folder. Server item types instead of media types,
 * so photos are found the same way as before videos were added.
 */
val photoPlayerFolderItemTypes = setOf(
	BaseItemKind.PHOTO,
	BaseItemKind.VIDEO,
	BaseItemKind.MOVIE,
	BaseItemKind.EPISODE,
	BaseItemKind.MUSIC_VIDEO,
	BaseItemKind.TRAILER,
)

/**
 * Videos and songs, which the photo player plays through instead of showing for a fixed time.
 */
val BaseItemDto.isClip get() = mediaType == MediaType.VIDEO || mediaType == MediaType.AUDIO

/**
 * Whether something moves on by itself: the slideshow, or a video or song that was not paused and has not ended.
 */
fun isPhotoPlayerPlaying(presentationActive: Boolean, item: BaseItemDto?, pausedClip: UUID?, finishedClip: UUID?) =
	presentationActive || (item != null && item.isClip && item.id != pausedClip && item.id != finishedClip)

/**
 * The positions of up to [count] items that follow [index] in an album of [size] items when moving by [step], nearest
 * first. Continues at the other end of the album and never includes [index] itself.
 */
fun upcomingIndexes(index: Int, step: Int, size: Int, count: Int): List<Int> =
	(1..minOf(count, size - 1)).map { Math.floorMod(index + it * step, size) }
