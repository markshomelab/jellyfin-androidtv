package org.jellyfin.androidtv.ui.browsing

import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.constant.Extras
import org.jellyfin.androidtv.ui.navigation.Destination
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.androidtv.ui.player.photo.FolderOpeningNotice
import org.jellyfin.androidtv.ui.player.photo.getFolderDestination
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.UUID

/**
 * The folders that folders were opened from, so going up from them does not have to ask the server.
 */
object ParentFolders {
	private val parents = mutableMapOf<UUID, BaseItemDto>()

	/** Remember that the folder with [childId] is in [parent]. */
	fun remember(childId: UUID, parent: BaseItemDto) {
		parents[childId] = parent
	}

	operator fun get(childId: UUID) = parents[childId]
}

private var openParentJob: Job? = null

/**
 * Open the folder that holds [folder]. Goes back when that is the previous screen, so it keeps its position and random
 * order. Otherwise the parent opens as a new screen and Back returns to [folder].
 */
fun Fragment.openParentFolder(folder: BaseItemDto) {
	// A second press must not go back twice
	if (openParentJob?.isActive == true) return

	val api by inject<ApiClient>()
	val navigationRepository by inject<NavigationRepository>()
	val context = requireContext().applicationContext
	// Captured now, while the screen exists: after waiting for the server it may be gone
	val owner = viewLifecycleOwner
	var parentName = ParentFolders[folder.id]?.name
	FolderOpeningNotice.start(context) { parentName }

	openParentJob = owner.lifecycleScope.launch {
		try {
			val parent = ParentFolders[folder.id] ?: findParentFolder(api, folder.id).also { ParentFolders.remember(folder.id, it) }
			parentName = parent.name
			val destination = getFolderDestination(parent)

			// Navigating while the app is in the background crashes, so wait until it is on screen
			owner.lifecycle.withStarted {
				if (navigationRepository.previousDestination.isSameFolder(destination)) {
					FolderOpeningNotice.finished()
					navigationRepository.goBack()
				} else {
					navigationRepository.navigate(destination)
				}
			}
		} catch (err: CancellationException) {
			FolderOpeningNotice.finished()
			throw err
		} catch (err: Exception) {
			FolderOpeningNotice.finished()
			Timber.e(err, "Unable to open the parent folder of ${folder.id}")
			val reason = err.message ?: err.javaClass.simpleName
			Toast.makeText(context, context.getString(R.string.msg_open_containing_folder_failed, reason), Toast.LENGTH_LONG).show()
		}
	}
}

/** Whether both screens show the same folder in the same way. */
fun Destination.Fragment?.isSameFolder(other: Destination.Fragment) =
	this != null && fragment == other.fragment && folderId != null && folderId == other.folderId

private val Destination.Fragment.folderId
	get() = arguments.getString(Extras.Folder)?.let { Json.decodeFromString<BaseItemDto>(it).id }

/**
 * Ask the server for the folder that holds the folder or video with [itemId]. Pass [knownParentId] when the item came
 * with it, that saves a request.
 */
suspend fun findParentFolder(
	api: ApiClient,
	itemId: UUID,
	knownParentId: UUID? = null,
): BaseItemDto = withContext(Dispatchers.IO) {
	val parentId = knownParentId ?: getFolderSummary(api, itemId)?.parentId
	val grandparentId = parentId?.let { getFolderSummary(api, it) }?.parentId
	val grandparent = grandparentId?.let { getFolderSummary(api, it) }

	if (parentId != null && grandparent != null && grandparent.type != BaseItemKind.AGGREGATE_FOLDER) {
		api.userLibraryApi.getItem(itemId = parentId).content
	} else {
		// The folders at the top of the server are the ones on its disk, not the libraries that show them. Only this
		// request translates them. It describes every folder up to the library, which is slow for deeper folders.
		api.libraryApi.getAncestors(itemId = itemId).content.firstOrNull() ?: error("The server did not return a folder")
	}
}

/** The item with [id] without the details that take the server long to count. */
private suspend fun getFolderSummary(api: ApiClient, id: UUID) = api.itemsApi.getItems(
	ids = listOf(id),
	fields = setOf(ItemFields.PARENT_ID),
	enableImages = false,
	enableUserData = false,
	enableTotalRecordCount = false,
).content.items.firstOrNull()
