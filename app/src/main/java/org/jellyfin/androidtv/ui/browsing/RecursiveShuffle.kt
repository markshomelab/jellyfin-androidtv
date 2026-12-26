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
import org.jellyfin.androidtv.data.repository.ItemRepository
import org.jellyfin.androidtv.ui.navigation.Destination
import org.jellyfin.androidtv.ui.navigation.Destinations
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.androidtv.ui.playback.PlaybackLauncher
import org.jellyfin.androidtv.ui.player.photo.PendingPhotoShuffle
import org.jellyfin.sdk.Jellyfin
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.HttpClientOptions
import org.jellyfin.sdk.api.client.exception.ApiClientException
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
	val playbackLauncher by inject<PlaybackLauncher>()
	val context = requireContext()
	val api = getShuffleApi()
	// Captured now, while the screen exists: after a long search it may be gone
	val owner = viewLifecycleOwner
	val status = ShuffleStatus(requireView())

	owner.lifecycleScope.launch {
		val found = AtomicInteger(0)
		val searched = AtomicInteger(0)
		status.show(context.getString(R.string.msg_recursive_shuffle_loading))
		val progress = launch {
			while (true) {
				delay(SHUFFLE_PROGRESS_INTERVAL)
				val count = found.get()
				val folders = searched.get()
				when {
					// Folders are counted too, the first ones often hold only other folders
					folders > 0 -> status.show(context.getString(R.string.msg_recursive_shuffle_progress_folders, count, folders))
					count > 0 -> status.show(context.getString(R.string.msg_recursive_shuffle_progress, count))
				}
			}
		}

		var error: Exception? = null
		val start: ShuffleStart? = try {
			if (isLibrary) {
				// Only counted here; the player asks for one item at a time
				val (photos, videos, songs) = coroutineScope {
					val photos = async { count(api, folderId, itemType = BaseItemKind.PHOTO).also(found::addAndGet) }
					val videos = async { count(api, folderId, mediaType = MediaType.VIDEO).also(found::addAndGet) }
					val songs = async { count(api, folderId, itemType = BaseItemKind.AUDIO).also(found::addAndGet) }
					Triple(photos.await(), videos.await(), songs.await())
				}
				Timber.i("Recursive shuffle of library $folderId found $photos photos, $videos videos, $songs songs")
				when {
					photos + videos + songs == 0 -> null
					// Only videos: the regular video player with a shuffled queue
					photos == 0 && songs == 0 -> {
						status.show(context.getString(R.string.msg_recursive_shuffle_preparing_videos))
						ShuffleStart.Videos(loadDetails(api, randomIds(api, folderId, mediaType = MediaType.VIDEO)))
					}
					else -> ShuffleStart.Slideshow(Destinations.photoPlayerLibraryShuffle(folderId, photos, videos, songs))
				}
			} else {
				// Collecting and shuffling a long list is kept off the thread that draws the screen
				val (ids, onlyVideos) = withContext(Dispatchers.Default) {
					walkFolders(folderId, found, searched) { id -> listFolder(api, id) }.let { (ids, onlyVideos) -> ids.shuffled() to onlyVideos }
				}
				Timber.i("Recursive shuffle of folder $folderId found ${ids.size} items, only videos: $onlyVideos")
				when {
					ids.isEmpty() -> null
					// Only videos: the regular video player with a shuffled queue
					onlyVideos -> {
						progress.cancel()
						status.show(context.getString(R.string.msg_recursive_shuffle_preparing_videos))
						ShuffleStart.Videos(loadDetails(api, ids.take(SHUFFLE_VIDEO_QUEUE_LIMIT)))
					}
					else -> {
						PendingPhotoShuffle.ids = ids
						ShuffleStart.Slideshow(Destinations.photoPlayerShuffledIds())
					}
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
			when {
				err != null -> showShuffleError(context, R.string.msg_recursive_shuffle_count_failed, err)
				start == null -> Toast.makeText(context, R.string.msg_no_playable_items, Toast.LENGTH_LONG).show()
				start is ShuffleStart.Slideshow -> navigationRepository.navigate(start.destination)
				start is ShuffleStart.Videos && start.items.isEmpty() -> Toast.makeText(context, R.string.msg_no_playable_items, Toast.LENGTH_LONG).show()
				start is ShuffleStart.Videos -> playbackLauncher.launch(context, start.items)
			}
		}
	}
}

/**
 * How a recursive shuffle starts: a slideshow that mixes photos, videos and songs, or, when a
 * folder holds only videos, the regular video player with a shuffled queue.
 */
private sealed interface ShuffleStart {
	data class Slideshow(val destination: Destination) : ShuffleStart
	data class Videos(val items: List<BaseItemDto>) : ShuffleStart
}

/**
 * Most videos in one shuffled video queue. Their full details are loaded before playback starts.
 */
private const val SHUFFLE_VIDEO_QUEUE_LIMIT = 500

/**
 * Items whose full details are loaded per request when building a video queue.
 */
private const val SHUFFLE_DETAILS_BATCH_SIZE = 25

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
		maxLines = 1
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
		// Make room for the new text, a longer message must not lose its end
		text.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
		if (popup.isShowing) {
			popup.update(text.measuredWidth, text.measuredHeight)
		} else if (parent.isAttachedToWindow) {
			popup.width = text.measuredWidth
			popup.height = text.measuredHeight
			val offset = (48 * parent.resources.displayMetrics.density).toInt()
			popup.showAtLocation(parent, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, offset)
		}
	}

	fun dismiss() {
		if (popup.isShowing) popup.dismiss()
	}
}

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
 * folder at a time. [found] counts them as they come in and [searched]
 * counts the folders, for the progress message. Also says
 * whether every one of them is a video.
 *
 * Recursive searches below a subfolder take the server minutes on large servers, even for a
 * folder of under 100 items. Listing a single folder's direct contents is answered from the
 * server's memory and is fast. Only IDs are kept (16 bytes each), never full item details.
 *
 * Every folder is opened, however many there are, and each only once. [list] reads one folder. A long search makes
 * thousands of requests, so a failed one is tried once more before the search is given up.
 */
internal suspend fun walkFolders(
	folderId: UUID,
	found: AtomicInteger,
	searched: AtomicInteger,
	list: suspend (UUID) -> Pair<List<UUID>, List<Pair<UUID, MediaType?>>>,
): Pair<List<UUID>, Boolean> = coroutineScope {
	val permits = Semaphore(SHUFFLE_PARALLEL_FOLDERS)
	val ids = mutableListOf<UUID>()
	var onlyVideos = true
	var pending = listOf(folderId)
	val known = hashSetOf(folderId)

	while (pending.isNotEmpty()) {
		val results = pending.map { id ->
			async(Dispatchers.IO) {
				permits.withPermit {
					try {
						list(id)
					} catch (err: ApiClientException) {
						Timber.w(err, "Unable to list folder $id, trying again")
						list(id)
					}
				}.also {
					found.addAndGet(it.second.size)
					searched.incrementAndGet()
				}
			}
		}.awaitAll()

		pending = results.flatMap { it.first }.filter { known.add(it) }
		results.forEach { (_, media) ->
			media.forEach { (id, mediaType) ->
				ids += id
				if (mediaType != MediaType.VIDEO) onlyVideos = false
			}
		}
	}

	ids to onlyVideos
}

/**
 * IDs of the direct subfolders of [folderId], and IDs and media types of its direct photos,
 * videos and songs.
 */
private suspend fun listFolder(api: ApiClient, folderId: UUID): Pair<List<UUID>, List<Pair<UUID, MediaType?>>> {
	val folders = api.itemsApi.getItems(
		parentId = folderId,
		recursive = false,
		filters = setOf(ItemFilter.IS_FOLDER),
		enableImages = false,
		enableUserData = false,
		enableTotalRecordCount = false,
	).content.items.map { it.id }

	val media = mutableListOf<Pair<UUID, MediaType?>>()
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
		).content.items.map { it.id to it.mediaType }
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

/**
 * IDs of up to [SHUFFLE_VIDEO_QUEUE_LIMIT] random items in [folderId] and all of its subfolders,
 * without repeats. Only used for whole libraries, where the server answers this quickly.
 */
private suspend fun randomIds(
	api: ApiClient,
	folderId: UUID,
	mediaType: MediaType,
): List<UUID> = withContext(Dispatchers.IO) {
	api.itemsApi.getItems(
		parentId = folderId,
		recursive = true,
		mediaTypes = setOf(mediaType),
		filters = setOf(ItemFilter.IS_NOT_FOLDER),
		sortBy = listOf(ItemSortBy.RANDOM),
		limit = SHUFFLE_VIDEO_QUEUE_LIMIT,
		enableImages = false,
		enableUserData = false,
		enableTotalRecordCount = false,
	).content.items.map { it.id }
}

/**
 * Full details (media sources, streams, chapters) for [ids], which the video player needs,
 * loaded a few small batches at a time and kept in the order of [ids]. A batch that fails is
 * skipped instead of failing the whole queue.
 */
private suspend fun loadDetails(
	api: ApiClient,
	ids: List<UUID>,
): List<BaseItemDto> = coroutineScope {
	val permits = Semaphore(SHUFFLE_PARALLEL_FOLDERS)
	val batches = ids.chunked(SHUFFLE_DETAILS_BATCH_SIZE).map { batch ->
		async(Dispatchers.IO) {
			permits.withPermit {
				runCatching {
					val byId = api.itemsApi.getItems(
						ids = batch,
						fields = ItemRepository.itemFields,
						enableTotalRecordCount = false,
					).content.items.associateBy { it.id }
					batch.mapNotNull { byId[it] }
				}
			}
		}
	}.awaitAll()

	val items = batches.flatMap { it.getOrDefault(emptyList()) }
	// Every batch failed: report why instead of saying there is nothing to play
	if (items.isEmpty() && ids.isNotEmpty()) throw batches.firstNotNullOf { it.exceptionOrNull() }
	items
}
