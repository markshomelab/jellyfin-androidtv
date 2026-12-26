package org.jellyfin.androidtv.ui.search

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.data.repository.ItemRepository
import org.jellyfin.androidtv.util.apiclient.PatientApi
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.ApiClientException
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemFilter
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import timber.log.Timber
import java.util.UUID

interface SearchRepository {
	suspend fun search(
		searchTerm: String,
		itemTypes: Collection<BaseItemKind>,
	): Result<List<BaseItemDto>>

	/** Search only in the library [libraryId]. */
	suspend fun searchLibrary(
		libraryId: UUID,
		searchTerm: String,
		itemTypes: Collection<BaseItemKind>,
		limit: Int,
	): Result<List<BaseItemDto>>

	/**
	 * Everything directly in the folder [folderId], including its subfolders. With [separately] the subfolders and the
	 * media are requested one after the other, like the folder shuffle does, so an item of another kind that the server
	 * or the app can't handle does not make the folder unreadable.
	 */
	suspend fun listFolder(folderId: UUID, separately: Boolean): List<FolderSearchEntry>

	/** The details of the items with [ids] and [itemTypes], in the same order. Items that no longer exist are left out. */
	suspend fun getItems(ids: List<UUID>, itemTypes: Collection<BaseItemKind>): Result<List<BaseItemDto>>
}

class SearchRepositoryImpl(
	private val apiClient: ApiClient,
	private val patientApi: PatientApi,
) : SearchRepository {
	companion object {
		private const val QUERY_LIMIT = 25
		private const val FOLDER_PAGE_SIZE = 2000
		private const val DETAILS_BATCH_SIZE = 50
	}

	override suspend fun search(
		searchTerm: String,
		itemTypes: Collection<BaseItemKind>,
	): Result<List<BaseItemDto>> = try {
		var request = GetItemsRequest(
			searchTerm = searchTerm,
			limit = QUERY_LIMIT,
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

	override suspend fun searchLibrary(
		libraryId: UUID,
		searchTerm: String,
		itemTypes: Collection<BaseItemKind>,
		limit: Int,
	): Result<List<BaseItemDto>> = try {
		val result = withContext(Dispatchers.IO) {
			patientApi.get().itemsApi.getItems(
				parentId = libraryId,
				searchTerm = searchTerm,
				includeItemTypes = itemTypes,
				limit = limit,
				imageTypeLimit = 1,
				fields = folderSearchFields(itemTypes),
				recursive = true,
				enableTotalRecordCount = false,
			).content
		}
		Result.success(result.items)
	} catch (e: ApiClientException) {
		Timber.e(e, "Failed to search library $libraryId for $itemTypes")
		Result.failure(e)
	}

	override suspend fun listFolder(folderId: UUID, separately: Boolean): List<FolderSearchEntry> = withContext(Dispatchers.IO) {
		if (separately) {
			val folders = listPages(GetItemsRequest(parentId = folderId, filters = setOf(ItemFilter.IS_FOLDER)))
			val media = listPages(
				GetItemsRequest(
					parentId = folderId,
					filters = setOf(ItemFilter.IS_NOT_FOLDER),
					mediaTypes = setOf(MediaType.PHOTO, MediaType.VIDEO, MediaType.AUDIO),
				)
			)
			folders + media
		} else {
			listPages(GetItemsRequest(parentId = folderId))
		}
	}

	private suspend fun listPages(request: GetItemsRequest): List<FolderSearchEntry> {
		val entries = mutableListOf<FolderSearchEntry>()
		do {
			val page = patientApi.get().itemsApi.getItems(
				request.copy(
					recursive = false,
					sortBy = listOf(ItemSortBy.SORT_NAME),
					startIndex = entries.size,
					limit = FOLDER_PAGE_SIZE,
					enableImages = false,
					enableUserData = false,
					enableTotalRecordCount = false,
				)
			).content.items
			entries += page.map {
				val name = it.name.orEmpty()
				FolderSearchEntry(it.id, normalizeSearchText(name), it.type, if (it.isFolder == true) name else null)
			}
		} while (page.size == FOLDER_PAGE_SIZE)
		return entries
	}

	override suspend fun getItems(ids: List<UUID>, itemTypes: Collection<BaseItemKind>): Result<List<BaseItemDto>> = try {
		val items = withContext(Dispatchers.IO) {
			ids.chunked(DETAILS_BATCH_SIZE).flatMap { batch ->
				patientApi.get().itemsApi.getItems(
					ids = batch,
					fields = folderSearchFields(itemTypes),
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

/**
 * What the results of a folder search show or need to open. There can be hundreds of them, so everything that the server
 * has to count or read for every single item is left out. Screens for one item request its other details themselves.
 */
fun folderSearchFields(itemTypes: Collection<BaseItemKind>) = buildSet {
	add(ItemFields.CAN_DELETE)
	add(ItemFields.DISPLAY_PREFERENCES_ID)
	add(ItemFields.PRIMARY_IMAGE_ASPECT_RATIO)

	// Songs play directly from the results
	if (BaseItemKind.AUDIO in itemTypes) {
		add(ItemFields.MEDIA_SOURCES)
		add(ItemFields.MEDIA_STREAMS)
	}
	// Shows the number of tracks
	if (BaseItemKind.MUSIC_ALBUM in itemTypes) add(ItemFields.CHILD_COUNT)
}
