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
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import java.util.UUID

/**
 * The photos the photo player steps through.
 */
interface PhotoAlbum {
	val size: Int

	/** Returns the photo at [index], or null when it no longer exists on the server. */
	suspend fun get(index: Int): BaseItemDto?

	/** Starts loading the photo at [index] so it is ready when the player gets there. */
	fun prefetch(index: Int) = Unit
}

class ListPhotoAlbum(private val items: List<BaseItemDto>) : PhotoAlbum {
	override val size get() = items.size
	override suspend fun get(index: Int) = items.getOrNull(index)
}

/**
 * Hands a shuffled list of photo IDs from the library grid to the photo player. The list can
 * hold hundreds of thousands of IDs, too many for navigation arguments.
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
			synchronized(cache) { if (cache[index] === request) cache.remove(index) }
			throw err
		}
	}

	override fun prefetch(index: Int) {
		if (index in 0 until size) load(index)
	}
}

/**
 * Photos with known IDs, already in the order to show them.
 */
class IdListPhotoAlbum(
	private val api: ApiClient,
	private val ids: List<UUID>,
	scope: CoroutineScope,
) : OnDemandPhotoAlbum(scope) {
	override val size get() = ids.size

	override suspend fun fetch(index: Int) = api.itemsApi.getItems(
		ids = listOf(ids[index]),
		fields = ItemRepository.itemFields,
		enableTotalRecordCount = false,
	).content.items.firstOrNull()
}

/**
 * Every photo below the library [parentId], in an order shuffled once on the device.
 *
 * Libraries can hold hundreds of thousands of photos, too many to download as one list. Instead
 * the device shuffles the positions 0 until [size] and asks the server for one photo at a time,
 * at the next shuffled position of a fixed (non-random) sort. Each photo therefore shows exactly
 * once per pass, and playback starts after a single small request.
 *
 * Only for whole libraries: the server answers these searches quickly there, but searches below
 * a subfolder can take minutes. Subfolders use [IdListPhotoAlbum] instead.
 */
class RecursiveShufflePhotoAlbum(
	private val api: ApiClient,
	private val parentId: UUID,
	override val size: Int,
	scope: CoroutineScope,
) : OnDemandPhotoAlbum(scope) {
	private val order = IntArray(size) { it }.apply { shuffle() }

	override suspend fun fetch(index: Int) = api.itemsApi.getItems(
		parentId = parentId,
		recursive = true,
		includeItemTypes = setOf(BaseItemKind.PHOTO),
		// A fixed order so the same position always means the same photo
		sortBy = listOf(ItemSortBy.SORT_NAME, ItemSortBy.DATE_CREATED),
		sortOrder = listOf(SortOrder.ASCENDING, SortOrder.ASCENDING),
		startIndex = order[index],
		limit = 1,
		fields = ItemRepository.itemFields,
		enableTotalRecordCount = false,
	).content.items.firstOrNull()
}
