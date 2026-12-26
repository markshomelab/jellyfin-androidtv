package org.jellyfin.androidtv.ui.player.photo

import org.jellyfin.androidtv.ui.itemhandling.ItemRowAdapter
import org.jellyfin.androidtv.ui.navigation.Destination
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import java.util.UUID

/**
 * The order of a library grid sorted by Random. The grid shuffles on the device, so the server can't repeat the order.
 *
 * @param query The query that lists the items in the grid
 * @param ids Every item in the grid (folders and videos too), in the order shown
 */
class GridPhotoOrder(
	val query: GetItemsRequest,
	val ids: List<UUID>,
) {
	/** Puts [items] in the order of the grid, leaving out items that are not in the grid. */
	fun sort(items: List<BaseItemDto>): List<BaseItemDto> {
		val itemsById = items.associateBy { it.id }
		return ids.mapNotNull { itemsById[it] }
	}
}

/**
 * Hands the order of the library grid to the photo player. The list of IDs can be too large for navigation arguments.
 */
object PendingGridPhotoOrder {
	var order: GridPhotoOrder? = null
}

/**
 * The photo player for a photo in this grid, stepping through the photos and videos in the same order as the grid.
 */
fun ItemRowAdapter.photoPlayerDestination(itemId: UUID, autoPlay: Boolean): Destination.Fragment {
	val query = randomOrderQuery
	val ids = randomOrderIds
	val order = if (sortBy == ItemSortBy.RANDOM && query != null && ids != null && itemId in ids) GridPhotoOrder(query, ids) else null

	PendingGridPhotoOrder.order = order
	return Destinations.photoPlayer(itemId, autoPlay, sortBy, sortOrder, useGridOrder = order != null)
}
