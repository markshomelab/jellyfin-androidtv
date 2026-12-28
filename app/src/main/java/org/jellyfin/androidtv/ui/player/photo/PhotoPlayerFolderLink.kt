package org.jellyfin.androidtv.ui.player.photo

import android.content.Context
import android.widget.Toast
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.ui.itemhandling.ItemLauncherHelper
import org.jellyfin.androidtv.ui.navigation.Destination
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.util.sdk.compat.copyWithDisplayPreferencesId
import org.jellyfin.androidtv.util.sdk.compat.getFolderDisplayPreferencesId
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind

/** Whether this is a whole library instead of a folder in one. */
val BaseItemDto.isLibraryRoot get() = type == BaseItemKind.COLLECTION_FOLDER || type == BaseItemKind.USER_VIEW

/** The folder that holds a slideshow item: its [name] and the screen that opens it. */
data class ContainingFolder(
	val name: String?,
	val destination: Destination.Fragment,
)

/**
 * The folder that holds [item], opened the same way as when browsing to it.
 */
suspend fun getContainingFolder(
	api: ApiClient,
	item: BaseItemDto,
): ContainingFolder {
	val parentId = item.parentId
	val folder = withContext(Dispatchers.IO) {
		// Slideshow items come with their parent ID (photoPlayerItemFields), so this is one small request
		if (parentId != null) api.userLibraryApi.getItem(itemId = parentId).content
		// Fallback for an item without it: the item's folders, nearest first (slower, returns every folder up to the library)
		else api.libraryApi.getAncestors(itemId = item.id).content.firstOrNull() ?: error("The server did not return a folder")
	}

	return ContainingFolder(folder.name, getFolderDestination(folder))
}

/**
 * The screen for [folder]. Library roots open like from the home screen, subfolders like from a library grid (ItemLauncher).
 */
suspend fun getFolderDestination(folder: BaseItemDto): Destination.Fragment {
	when {
		folder.isLibraryRoot -> return ItemLauncherHelper.getUserViewDestination(folder)
		folder.type == BaseItemKind.SEASON -> return Destinations.folderBrowser(folder)
		folder.type == BaseItemKind.SERIES -> return Destinations.itemDetails(folder.id)
	}

	val folderPreferencesId = folder.getFolderDisplayPreferencesId()
	val openedFolder =
		if (folderPreferencesId == folder.displayPreferencesId) folder
		else folder.copyWithDisplayPreferencesId(folderPreferencesId)
	return Destinations.libraryBrowser(openedFolder, null)
}

/**
 * Shows "Opening <folder>…" when opening a folder from the slideshow takes longer than [DELAY_MS], so a slow open
 * still shows that the press worked while a quick one shows nothing. The folder grid calls [finished] once its items
 * are loaded, which also takes the message away.
 */
object FolderOpeningNotice {
	private const val DELAY_MS = 500L

	private var job: Job? = null
	private var toast: Toast? = null

	/** Start counting. [name] is read when the message is due, so a name that arrives late is still used. */
	fun start(context: Context, name: () -> String?) {
		finished()
		val appContext = context.applicationContext
		job = ProcessLifecycleOwner.get().lifecycleScope.launch {
			delay(DELAY_MS)
			val folderName = name()
			val text =
				if (folderName.isNullOrBlank()) appContext.getString(R.string.msg_opening_folder)
				else appContext.getString(R.string.msg_opening_named_folder, folderName)
			toast = Toast.makeText(appContext, text, Toast.LENGTH_SHORT).also { it.show() }
		}
	}

	@JvmStatic
	fun finished() {
		job?.cancel()
		job = null
		toast?.cancel()
		toast = null
	}
}
