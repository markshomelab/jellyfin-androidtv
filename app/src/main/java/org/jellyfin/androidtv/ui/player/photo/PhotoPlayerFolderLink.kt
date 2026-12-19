package org.jellyfin.androidtv.ui.player.photo

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.preference.PreferencesRepository
import org.jellyfin.androidtv.ui.navigation.Destination
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.util.sdk.compat.copyWithDisplayPreferencesId
import org.jellyfin.androidtv.util.sdk.compat.getFolderDisplayPreferencesId
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind

private val libraryRootKinds = setOf(BaseItemKind.COLLECTION_FOLDER, BaseItemKind.USER_VIEW)

/**
 * The library grid of the folder that holds [item], opening with [item] focused.
 *
 * The folder is opened with the same display settings id as when browsing to it, and the folders above it are linked
 * as its parents, so it inherits their display settings (image size and type, grid direction) just like when the user
 * browses down to it from the library.
 */
suspend fun getContainingFolderDestination(
	api: ApiClient,
	preferencesRepository: PreferencesRepository,
	item: BaseItemDto,
): Destination.Fragment {
	// Nearest folder first, up to the library itself
	val ancestors = withContext(Dispatchers.IO) {
		api.libraryApi.getAncestors(itemId = item.id).content
	}
	val chain = buildList {
		for (ancestor in ancestors) {
			add(ancestor)
			if (ancestor.type in libraryRootKinds) break
		}
	}
	require(chain.isNotEmpty()) { "The server did not return a folder" }

	// Library roots keep the server's id (like when opened from the home screen), subfolders get their own
	fun BaseItemDto.preferencesId(): String =
		if (type in libraryRootKinds) requireNotNull(displayPreferencesId) { "Library has no display settings id" }
		else getFolderDisplayPreferencesId()

	// Link and load from the library down, so every folder's parent settings are ready before its child needs them
	for (index in chain.indices.reversed()) {
		val id = chain[index].preferencesId()
		chain.getOrNull(index + 1)?.let { parent ->
			preferencesRepository.setLibraryPreferencesParent(id, parent.preferencesId())
		}
		preferencesRepository.loadLibraryPreferences(id)
	}

	val folder = chain.first()
	val folderPreferencesId = folder.preferencesId()
	val openedFolder =
		if (folderPreferencesId == folder.displayPreferencesId) folder
		else folder.copyWithDisplayPreferencesId(folderPreferencesId)

	return Destinations.libraryBrowserFocused(openedFolder, item.id)
}
