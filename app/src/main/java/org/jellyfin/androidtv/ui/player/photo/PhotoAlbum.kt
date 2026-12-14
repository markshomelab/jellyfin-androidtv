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
 * Every photo below [parentId] (all subfolders included), in an order shuffled once on the device.
 *
 * Folders can hold hundreds of thousands of photos, too many to download as one list. Instead
 * the device shuffles the positions 0 until [size] and asks the server for one photo at a time,
 * at the next shuffled position of a fixed (non-random) sort. Each photo therefore shows exactly
 * once per pass, and playback starts after a single small request.
 */
class RecursiveShufflePhotoAlbum(
	private val api: ApiClient,
	private val parentId: UUID,
	override val size: Int,
	private val scope: CoroutineScope,
) : PhotoAlbum {
	companion object {
		private const val CACHE_SIZE = 16
	}

	private val order = IntArray(size) { it }.apply { shuffle() }

	private val cache = object : LinkedHashMap<Int, Deferred<BaseItemDto?>>(CACHE_SIZE, 0.75f, true) {
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Deferred<BaseItemDto?>>) = size > CACHE_SIZE
	}

	private fun load(index: Int): Deferred<BaseItemDto?> = synchronized(cache) {
		cache.getOrPut(index) {
			scope.async(Dispatchers.IO) {
				api.itemsApi.getItems(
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
		}
	}

	override suspend fun get(index: Int): BaseItemDto? {
		if (index !in 0 until size) return null

		val request = load(index)
		return try {
			request.await()
		} catch (err: Exception) {
			// Forget failed requests so the next visit retries
			synchronized(cache) { if (cache[index] === request) cache.remove(index) }
			throw err
		}
	}

	override fun prefetch(index: Int) {
		if (index in 0 until size) load(index)
	}
}
