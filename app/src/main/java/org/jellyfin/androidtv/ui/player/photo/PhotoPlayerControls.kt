package org.jellyfin.androidtv.ui.player.photo

import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.ui.base.Icon
import org.jellyfin.androidtv.ui.base.button.IconButton
import org.jellyfin.androidtv.ui.navigation.NavigationRepository
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import timber.log.Timber

@Composable
fun PhotoPlayerControls() {
	val viewModel = koinViewModel<PhotoPlayerViewModel>()
	val presentationActive by viewModel.presentationActive.collectAsState()
	val currentItem by viewModel.currentItem.collectAsState()
	val openContainingFolder = rememberOpenContainingFolder(currentItem)

	Box(
		modifier = Modifier
			.fillMaxWidth()
			.focusRestorer()
			.focusGroup(),
	) {
		Row(
			horizontalArrangement = Arrangement.spacedBy(12.dp),
			modifier = Modifier.align(Alignment.Center),
		) {
			PreviousButton(
				onClick = { viewModel.showPrevious() },
			)

			PlayPauseButton(
				presentationActive = presentationActive,
				onSetPresentationActive = { presentationActive ->
					if (presentationActive) viewModel.startPresentation()
					else viewModel.stopPresentation()
				},
			)

			NextButton(
				onClick = { viewModel.showNext() },
			)
		}

		Row(
			horizontalArrangement = Arrangement.spacedBy(12.dp),
			modifier = Modifier.align(Alignment.CenterEnd),
		) {
			if (openContainingFolder != null) {
				FolderButton(
					onClick = openContainingFolder,
				)
			}

			SettingsButton(
				onClick = { viewModel.setSettingsVisible(true) },
			)
		}
	}
}

@Composable
private fun PreviousButton(
	onClick: () -> Unit,
) {
	IconButton(
		onClick = onClick,
	) {
		Icon(
			imageVector = ImageVector.vectorResource(R.drawable.ic_previous),
			contentDescription = stringResource(R.string.lbl_prev_item),
		)
	}
}

@Composable
private fun NextButton(
	onClick: () -> Unit,
) {
	IconButton(
		onClick = onClick,
	) {
		Icon(
			imageVector = ImageVector.vectorResource(R.drawable.ic_next),
			contentDescription = stringResource(R.string.lbl_next_item),
		)
	}
}

@Composable
private fun PlayPauseButton(
	presentationActive: Boolean,
	onSetPresentationActive: (presentationActive: Boolean) -> Unit,
) {
	val focusRequester = remember { FocusRequester() }
	IconButton(
		onClick = {
			onSetPresentationActive(!presentationActive)
		},
		modifier = Modifier
			.focusRequester(focusRequester)
			.onVisibilityChanged {
				focusRequester.requestFocus()
			}
	) {
		AnimatedContent(presentationActive) { presentationActive ->
			if (presentationActive) {
				Icon(
					imageVector = ImageVector.vectorResource(R.drawable.ic_pause),
					contentDescription = stringResource(R.string.lbl_pause),
				)
			} else {
				Icon(
					imageVector = ImageVector.vectorResource(R.drawable.ic_play),
					contentDescription = stringResource(R.string.lbl_play),
				)
			}
		}
	}
}

@Composable
private fun FolderButton(
	onClick: () -> Unit,
) {
	IconButton(
		onClick = onClick,
	) {
		Icon(
			imageVector = ImageVector.vectorResource(R.drawable.ic_folder),
			contentDescription = stringResource(R.string.lbl_open_containing_folder),
		)
	}
}

/**
 * Pauses the slideshow and opens the folder that holds [item]. Back returns to the paused slideshow.
 *
 * The folder is looked up as soon as the controls are shown for an item, so by the time the user has moved to the
 * button and pressed it, the folder can open right away instead of waiting for the server.
 */
@Composable
private fun rememberOpenContainingFolder(item: BaseItemDto?): (() -> Unit)? {
	val viewModel = koinViewModel<PhotoPlayerViewModel>()
	val api = koinInject<ApiClient>()
	val navigationRepository = koinInject<NavigationRepository>()
	val context = LocalContext.current
	val scope = rememberCoroutineScope()
	var opening by remember { mutableStateOf(false) }

	val lookup = remember(item?.id) {
		// Failures are kept in the result so they can't cancel the scope; the click tries again
		item?.let { scope.async { runCatching { getContainingFolder(api, it) } } }
	}
	DisposableEffect(lookup) {
		onDispose { lookup?.cancel() }
	}

	if (item == null || lookup == null) return null
	return {
		if (!opening) {
			opening = true
			viewModel.stopPresentation()
			var folderName: String? = null
			FolderOpeningNotice.start(context) { folderName }
			scope.launch {
				try {
					val folder = lookup.await().getOrElse { error ->
						if (error is CancellationException) throw error
						getContainingFolder(api, item)
					}
					folderName = folder.name
					navigationRepository.navigate(folder.destination)
				} catch (err: CancellationException) {
					throw err
				} catch (err: Exception) {
					FolderOpeningNotice.finished()
					Timber.e(err, "Unable to open the folder of ${item.id}")
					Toast.makeText(
						context,
						context.getString(R.string.msg_open_containing_folder_failed, err.message ?: err.javaClass.simpleName),
						Toast.LENGTH_LONG,
					).show()
				} finally {
					opening = false
				}
			}
		}
	}
}

@Composable
private fun SettingsButton(
	onClick: () -> Unit,
) {
	IconButton(
		onClick = onClick,
	) {
		Icon(
			imageVector = ImageVector.vectorResource(R.drawable.ic_settings),
			contentDescription = stringResource(R.string.lbl_settings),
		)
	}
}
