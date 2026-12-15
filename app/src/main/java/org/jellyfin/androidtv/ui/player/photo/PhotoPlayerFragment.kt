package org.jellyfin.androidtv.ui.player.photo

import android.os.Bundle
import android.widget.Toast
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.compose.content
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.filterNotNull
import org.jellyfin.androidtv.ui.playback.PlaybackLauncher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.androidtv.ui.base.BaseScreen
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

class PhotoPlayerFragment : Fragment() {
	companion object {
		const val ARGUMENT_ITEM_ID = "item_id"
		const val ARGUMENT_ALBUM_SORT_BY = "album_sort_by"
		const val ARGUMENT_ALBUM_SORT_ORDER = "album_sort_order"
		const val ARGUMENT_AUTO_PLAY = "auto_play"
		const val ARGUMENT_SHUFFLE_PARENT_ID = "shuffle_parent_id"
		const val ARGUMENT_SHUFFLE_COUNTS = "shuffle_counts"
		const val ARGUMENT_SHUFFLE_IDS = "shuffle_ids"
	}

	private val viewModel by viewModel<PhotoPlayerViewModel>()
	private val navigationRepository by inject<NavigationRepository>()
	private val playbackLauncher by inject<PlaybackLauncher>()

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)

		// Shuffles open videos in the regular video player, for its full controls
		lifecycleScope.launch {
			repeatOnLifecycle(Lifecycle.State.RESUMED) {
				viewModel.videoToPlay.filterNotNull().collect { item ->
					viewModel.onVideoHandedOff(item)
					playbackLauncher.launch(requireContext(), listOf(item))
				}
			}
		}

		// Load requested item in viewmodel
		lifecycleScope.launch {
			val shuffleParentId = arguments?.getString(ARGUMENT_SHUFFLE_PARENT_ID)?.toUUIDOrNull()
			val shuffleIds = if (arguments?.getBoolean(ARGUMENT_SHUFFLE_IDS) == true) PendingPhotoShuffle.ids else null
			if (shuffleParentId != null || arguments?.getBoolean(ARGUMENT_SHUFFLE_IDS) == true) {
				try {
					when {
						shuffleIds != null -> viewModel.loadShuffledIds(shuffleIds)
						shuffleParentId != null -> {
							val counts = arguments?.getIntArray(ARGUMENT_SHUFFLE_COUNTS) ?: IntArray(3)
							viewModel.loadLibraryShuffle(shuffleParentId, counts[0], counts[1], counts[2])
						}
						// The app was restarted and the shuffled list is gone
						else -> error("Shuffle list no longer available")
					}
					viewModel.startPresentation()
				} catch (err: CancellationException) {
					throw err
				} catch (err: Exception) {
					// A slow or unreachable server must not crash the app
					Timber.e(err, "Unable to start shuffled slideshow")
					context?.let { Toast.makeText(it, getString(R.string.msg_recursive_shuffle_load_failed, err.message ?: err.javaClass.simpleName), Toast.LENGTH_LONG).show() }
					navigationRepository.goBack()
				}
				return@launch
			}

			val itemId = requireNotNull(arguments?.getString(ARGUMENT_ITEM_ID)?.toUUIDOrNull())
			val albumSortBy = arguments?.getString(ARGUMENT_ALBUM_SORT_BY)?.let {
				ItemSortBy.Companion.fromNameOrNull(it)
			} ?: ItemSortBy.SORT_NAME
			val albumSortOrder = arguments?.getString(ARGUMENT_ALBUM_SORT_ORDER)?.let {
				SortOrder.Companion.fromNameOrNull(it)
			} ?: SortOrder.ASCENDING
			viewModel.loadItem(itemId, setOf(albumSortBy), albumSortOrder)

			val autoPlay = arguments?.getBoolean(ARGUMENT_AUTO_PLAY) == true
			if (autoPlay) viewModel.startPresentation()
		}
	}

	override fun onResume() {
		super.onResume()
		viewModel.onReturnedFromVideo()
	}

	override fun onCreateView(
		inflater: LayoutInflater,
		container: ViewGroup?,
		savedInstanceState: Bundle?
	) = content {
		BaseScreen {
			PhotoPlayerScreen()
		}
	}
}
