package org.jellyfin.androidtv.ui.search

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.data.repository.ItemRepository
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.ApiClientException
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber
import java.util.UUID

interface SearchRepository {
	suspend fun search(
		searchTerm: String,
		itemTypes: Collection<BaseItemKind>,
		parentId: UUID? = null,
		limit: Int = SEARCH_LIMIT,
	): Result<List<BaseItemDto>>

	/** Everything directly in the folder [folderId], including its subfolders. */
	suspend fun listFolder(folderId: UUID): List<FolderSearchEntry>

	/** The details of the items with [ids], in the same order. Items that no longer exist are left out. */
	suspend fun getItems(ids: List<UUID>): Result<List<BaseItemDto>>
}

/** Most results per group in a search of the whole server. */
const val SEARCH_LIMIT = 25

class SearchRepositoryImpl(
	private val apiClient: ApiClient
) : SearchRepository {
	companion object {
		private const val FOLDER_PAGE_SIZE = 2000
		private const val DETAILS_BATCH_SIZE = 50
	}

	override suspend fun search(
		searchTerm: String,
		itemTypes: Collection<BaseItemKind>,
		parentId: UUID?,
		limit: Int,
	): Result<List<BaseItemDto>> = try {
		var request = GetItemsRequest(
			searchTerm = searchTerm,
			parentId = parentId,
			limit = limit,
			imageTypeLimit = 1,
			includeItemTypes = itemTypes,
			fields = ItemRepository.itemFields,
			recursive = true,
			enableTotalRecordCount = false,
		)

		// Special case for video row
		if (itemTypes.size == 1 && itemTypes.first() == BaseItemKind.VIDEO) {
			request = request.copy(
				mediaTypes = setOf(MediaType.VIDEO),
				includeItemTypes = null,
				excludeItemTypes = setOf(BaseItemKind.MOVIE, BaseItemKind.EPISODE, BaseItemKind.TV_CHANNEL)
			)
		}

		val result = withContext(Dispatchers.IO) {
			apiClient.itemsApi.getItems(request).content
		}

		Result.success(result.items)
	} catch (e: ApiClientException) {
		Timber.e(e, "Failed to search for items")
		Result.failure(e)
	}

	override suspend fun listFolder(folderId: UUID): List<FolderSearchEntry> = withContext(Dispatchers.IO) {
		val entries = mutableListOf<FolderSearchEntry>()
		do {
			val page = apiClient.itemsApi.getItems(
				parentId = folderId,
				recursive = false,
				sortBy = listOf(ItemSortBy.SORT_NAME),
				startIndex = entries.size,
				limit = FOLDER_PAGE_SIZE,
				enableImages = false,
				enableUserData = false,
				enableTotalRecordCount = false,
			).content.items
			entries += page.map { FolderSearchEntry(it.id, normalizeSearchText(it.name.orEmpty()), it.type, it.isFolder == true) }
		} while (page.size == FOLDER_PAGE_SIZE)
		entries
	}

	override suspend fun getItems(ids: List<UUID>): Result<List<BaseItemDto>> = try {
		val items = withContext(Dispatchers.IO) {
			ids.chunked(DETAILS_BATCH_SIZE).flatMap { batch ->
				apiClient.itemsApi.getItems(
					ids = batch,
					fields = ItemRepository.itemFields,
					imageTypeLimit = 1,
					enableTotalRecordCount = false,
				).content.items
			}.associateBy { it.id }
		}
		Result.success(ids.mapNotNull { items[it] })
	} catch (e: ApiClientException) {
		Timber.e(e, "Failed to load found items")
		Result.failure(e)
	}
}
