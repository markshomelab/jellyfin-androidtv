package org.jellyfin.androidtv.ui.player.photo

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.ui.itemhandling.ItemLauncherHelper
import org.jellyfin.androidtv.ui.navigation.Destination
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.util.sdk.compat.copyWithDisplayPreferencesId
import org.jellyfin.androidtv.util.sdk.compat.getFolderDisplayPreferencesId
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind

/**
 * The library grid of the folder that holds [item], opened the same way as when browsing to it.
 */
suspend fun getContainingFolderDestination(
	api: ApiClient,
	item: BaseItemDto,
): Destination.Fragment {
	// Slideshow items are loaded without their parent ID, so ask the server for the item's folders (nearest first).
	// This is one request that returns the folder itself, ready to open.
	val folder = withContext(Dispatchers.IO) {
		api.libraryApi.getAncestors(itemId = item.id).content
	}.firstOrNull() ?: error("The server did not return a folder")

	// Library roots open like from the home screen, subfolders like from a library grid (ItemLauncher)
	if (folder.type == BaseItemKind.COLLECTION_FOLDER || folder.type == BaseItemKind.USER_VIEW) {
		return ItemLauncherHelper.getUserViewDestination(folder)
	}

	val folderPreferencesId = folder.getFolderDisplayPreferencesId()
	val openedFolder =
		if (folderPreferencesId == folder.displayPreferencesId) folder
		else folder.copyWithDisplayPreferencesId(folderPreferencesId)
	return Destinations.libraryBrowser(openedFolder, null)
}
