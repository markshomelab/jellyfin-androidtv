package org.jellyfin.androidtv.ui.itemhandling

import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.jellyfin.androidtv.ui.browsing.BrowsingUtils
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.request.GetItemsRequest

/**
 * The first items of a folder, requested while its display settings are still loading. The settings decide the sort order and
 * filters, so the default ones are assumed. When the folder turns out to use others the request is dropped.
 */
class EarlyGridItems(
	private val query: GetItemsRequest,
	scope: CoroutineScope,
	load: suspend (GetItemsRequest) -> BaseItemDtoQueryResult,
) {
	private val items = scope.async(Dispatchers.IO) { load(query) }

	/** The early request when it is the same as [actualQuery], otherwise it is stopped. */
	fun takeFor(actualQuery: GetItemsRequest): Deferred<BaseItemDtoQueryResult>? {
		if (actualQuery == query) return items

		items.cancel()
		return null
	}
}

/** The request a library grid makes for the first items of [folder] when it has no sort order or filters of its own. */
fun createDefaultGridQuery(folder: BaseItemDto, limit: Int) = BrowsingUtils.createBrowseGridItemsRequest(folder).copy(
	filters = emptySet(),
	sortBy = setOf(ItemSortBy.SORT_NAME),
	sortOrder = setOf(SortOrder.ASCENDING),
	startIndex = 0,
	limit = limit,
)

fun requestGridItemsEarly(api: ApiClient, folder: BaseItemDto, limit: Int) = EarlyGridItems(
	query = createDefaultGridQuery(folder, limit),
	scope = ProcessLifecycleOwner.get().lifecycleScope,
	load = { query -> api.itemsApi.getItems(query).content },
)
