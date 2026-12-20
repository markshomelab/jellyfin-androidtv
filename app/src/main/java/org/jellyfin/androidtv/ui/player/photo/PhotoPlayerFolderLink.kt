package org.jellyfin.androidtv.ui.player.photo

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.ui.itemhandling.ItemLauncherHelper
import org.jellyfin.androidtv.ui.navigation.Destination
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.util.sdk.compat.copyWithDisplayPreferencesId
import org.jellyfin.androidtv.util.sdk.compat.getFolderDisplayPreferencesId
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind

/**
 * The library grid of the folder that holds [item], opened the same way as when browsing to it.
 */
suspend fun getContainingFolderDestination(
	api: ApiClient,
	item: BaseItemDto,
): Destination.Fragment {
	val parentId = requireNotNull(item.parentId) { "The item has no folder" }
	val folder = withContext(Dispatchers.IO) {
		api.userLibraryApi.getItem(itemId = parentId).content
	}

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
