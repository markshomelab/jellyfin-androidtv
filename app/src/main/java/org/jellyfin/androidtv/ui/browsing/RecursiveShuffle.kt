package org.jellyfin.androidtv.ui.browsing

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.androidtv.ui.player.photo.PendingPhotoShuffle
import org.jellyfin.sdk.Jellyfin
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.HttpClientOptions
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFilter
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.MediaType
import org.koin.android.ext.android.get
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Searching a large folder tree for videos can take the server longer than the app's usual
 * 30 second limit, so shuffle queries get their own, more patient, API client.
 */
private val SHUFFLE_TIMEOUT = 3.minutes

private var shuffleApiCache: Pair<List<String?>, ApiClient>? = null

private fun Fragment.getShuffleApi(): ApiClient {
	val api = get<ApiClient>()
	val key = listOf(api.baseUrl, api.accessToken)
	shuffleApiCache?.let { (cachedKey, cachedApi) -> if (cachedKey == key) return cachedApi }

	val shuffleApi = get<Jellyfin>().createApi(
		baseUrl = api.baseUrl,
		accessToken = api.accessToken,
		clientInfo = api.clientInfo,
		deviceInfo = api.deviceInfo,
		httpClientOptions = get<HttpClientOptions>().copy(
			requestTimeout = SHUFFLE_TIMEOUT,
			socketTimeout = SHUFFLE_TIMEOUT,
		),
	)
	shuffleApiCache = key to shuffleApi
	return shuffleApi
}

/**
 * Play everything in [folder] and all of its subfolders, photos, videos and songs mixed together,
 * in one shuffled run without repeats. The photo player shows photos for the slideshow delay and
 * plays videos and songs through.
 *
 * A message with a running count stays on screen while the search runs. Leaving the screen
 * (for example with Back) cancels the search quietly.
 */
fun Fragment.startRecursiveShuffle(folder: BaseItemDto) {
	val folderId = folder.id
	// The server answers searches through a whole library quickly, but searches inside a
	// subfolder can take minutes, so subfolders are walked one folder at a time instead.
	val isLibrary = folder.type == BaseItemKind.COLLECTION_FOLDER || folder.type == BaseItemKind.USER_VIEW
	val navigationRepository by inject<NavigationRepository>()
	val context = requireContext()
	val api = getShuffleApi()
	// Captured now, while the screen exists: after a long search it may be gone
	val owner = viewLifecycleOwner
	val status = ShuffleStatus(requireView())

	owner.lifecycleScope.launch {
		val found = AtomicInteger(0)
		status.show(context.getString(R.string.msg_recursive_shuffle_loading))
		val progress = launch {
			while (true) {
				delay(SHUFFLE_PROGRESS_INTERVAL)
				val count = found.get()
				if (count > 0) status.show(context.getString(R.string.msg_recursive_shuffle_progress, count))
			}
		}

		var error: Exception? = null
		val destination = try {
			if (isLibrary) {
				// Only counted here; the player asks for one item at a time
				val (photos, videos, songs) = coroutineScope {
					val photos = async { count(api, folderId, itemType = BaseItemKind.PHOTO) }
					val videos = async { count(api, folderId, mediaType = MediaType.VIDEO) }
					val songs = async { count(api, folderId, itemType = BaseItemKind.AUDIO) }
					Triple(photos.await(), videos.await(), songs.await())
				}
				Timber.i("Recursive shuffle of library $folderId found $photos photos, $videos videos, $songs songs")
				if (photos + videos + songs == 0) null
				else Destinations.photoPlayerLibraryShuffle(folderId, photos, videos, songs)
			} else {
				// Collecting and shuffling a long list is kept off the thread that draws the screen
				val ids = withContext(Dispatchers.Default) { walkFolders(api, folderId, found).shuffled() }
				Timber.i("Recursive shuffle of folder $folderId found ${ids.size} items")
				if (ids.isEmpty()) null
				else {
					PendingPhotoShuffle.ids = ids
					Destinations.photoPlayerShuffledIds()
				}
			}
		} catch (err: CancellationException) {
			// The screen was closed during the search: stop quietly
			throw err
		} catch (err: Exception) {
			Timber.e(err, "Unable to search folder for recursive shuffle")
			error = err
			null
		} finally {
			progress.cancel()
			status.dismiss()
		}

		// Navigating while the app is in the background crashes, so wait until it is on screen
		owner.lifecycle.withStarted {
			val err = error
			if (err != null) showShuffleError(context, R.string.msg_recursive_shuffle_count_failed, err)
			else if (destination == null) Toast.makeText(context, R.string.msg_no_playable_items, Toast.LENGTH_LONG).show()
			else navigationRepository.navigate(destination)
		}
	}
}

/**
 * How often the running count in the search message is refreshed.
 */
private val SHUFFLE_PROGRESS_INTERVAL = 500.milliseconds

/**
 * A message near the top of the screen that stays up for the whole search, unlike a toast.
 * It never takes focus, so Back still leaves the screen.
 */
private class ShuffleStatus(private val parent: View) {
	private val text = TextView(parent.context).apply {
		setTextColor(Color.WHITE)
		textSize = 18f
		val padding = (16 * resources.displayMetrics.density).toInt()
		setPadding(padding, padding / 2, padding, padding / 2)
		background = GradientDrawable().apply {
			setColor(Color.argb(220, 32, 32, 32))
			cornerRadius = 12 * resources.displayMetrics.density
		}
	}

	private val popup = PopupWindow(text, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, false).apply {
		isTouchable = false
		isOutsideTouchable = false
	}

	fun show(message: String) {
		text.text = message
		// A showing popup resizes itself to the new text
		if (!popup.isShowing && parent.isAttachedToWindow) {
			val offset = (48 * parent.resources.displayMetrics.density).toInt()
			popup.showAtLocation(parent, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, offset)
		}
	}

	fun dismiss() {
		if (popup.isShowing) popup.dismiss()
	}
}

/**
 * Most subfolders opened when walking a folder tree, to bound the number of requests.
 */
private const val SHUFFLE_MAX_FOLDERS = 5000

/**
 * Folders listed at the same time when walking a folder tree.
 */
private const val SHUFFLE_PARALLEL_FOLDERS = 4

/**
 * Items listed per request when reading one folder's contents.
 */
private const val SHUFFLE_PAGE_SIZE = 2000

/**
 * IDs of every photo, video and song in [folderId] and all of its subfolders, found by listing one
 * folder at a time. [found] counts them as they come in, for the progress message.
 *
 * Recursive searches below a subfolder take the server minutes on large servers, even for a
 * folder of under 100 items. Listing a single folder's direct contents is answered from the
 * server's memory and is fast. Only IDs are kept (16 bytes each), never full item details.
 */
private suspend fun walkFolders(
	api: ApiClient,
	folderId: UUID,
	found: AtomicInteger,
): List<UUID> = coroutineScope {
	val permits = Semaphore(SHUFFLE_PARALLEL_FOLDERS)
	val ids = mutableListOf<UUID>()
	var pending = listOf(folderId)
	var opened = 0

	while (pending.isNotEmpty() && opened < SHUFFLE_MAX_FOLDERS) {
		val level = pending.take(SHUFFLE_MAX_FOLDERS - opened)
		opened += level.size

		val results = level.map { id ->
			async(Dispatchers.IO) {
				permits.withPermit { listFolder(api, id) }.also { found.addAndGet(it.second.size) }
			}
		}.awaitAll()

		pending = results.flatMap { it.first }
		results.forEach { (_, media) -> ids += media }
	}

	ids
}

/**
 * IDs of the direct subfolders of [folderId] and of its direct photos, videos and songs.
 */
private suspend fun listFolder(api: ApiClient, folderId: UUID): Pair<List<UUID>, List<UUID>> {
	val folders = api.itemsApi.getItems(
		parentId = folderId,
		recursive = false,
		filters = setOf(ItemFilter.IS_FOLDER),
		enableImages = false,
		enableUserData = false,
		enableTotalRecordCount = false,
	).content.items.map { it.id }

	val media = mutableListOf<UUID>()
	do {
		val page = api.itemsApi.getItems(
			parentId = folderId,
			recursive = false,
			mediaTypes = setOf(MediaType.PHOTO, MediaType.VIDEO, MediaType.AUDIO),
			filters = setOf(ItemFilter.IS_NOT_FOLDER),
			sortBy = listOf(ItemSortBy.SORT_NAME),
			startIndex = media.size,
			limit = SHUFFLE_PAGE_SIZE,
			enableImages = false,
			enableUserData = false,
			enableTotalRecordCount = false,
		).content.items.map { it.id }
		media += page
	} while (page.size == SHUFFLE_PAGE_SIZE)

	return folders to media
}

/**
 * Number of items of [itemType] or [mediaType] in [folderId] and all of its subfolders.
 */
private suspend fun count(
	api: ApiClient,
	folderId: UUID,
	itemType: BaseItemKind? = null,
	mediaType: MediaType? = null,
): Int = withContext(Dispatchers.IO) {
	api.itemsApi.getItems(
		parentId = folderId,
		recursive = true,
		includeItemTypes = itemType?.let { setOf(it) },
		mediaTypes = mediaType?.let { setOf(it) },
		filters = setOf(ItemFilter.IS_NOT_FOLDER),
		limit = 1,
		enableImages = false,
		enableUserData = false,
		enableTotalRecordCount = true,
	).content.totalRecordCount
}

private fun showShuffleError(context: Context, @StringRes message: Int, err: Throwable) {
	val reason = err.message?.take(120) ?: err.javaClass.simpleName
	Toast.makeText(context, context.getString(message, reason), Toast.LENGTH_LONG).show()
}
