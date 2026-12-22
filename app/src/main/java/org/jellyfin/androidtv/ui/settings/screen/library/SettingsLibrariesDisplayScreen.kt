package org.jellyfin.androidtv.ui.settings.screen.library

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.constant.GridDirection
import org.jellyfin.androidtv.data.repository.UserViewsRepository
import org.jellyfin.androidtv.preference.LibraryPreferences
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.form.Checkbox
import org.jellyfin.androidtv.ui.base.list.ListButton
import org.jellyfin.androidtv.ui.base.list.ListSection
import org.jellyfin.androidtv.ui.navigation.LocalRouter
import org.jellyfin.androidtv.ui.navigation.focus.focusKey
import org.jellyfin.androidtv.ui.settings.Routes
import org.jellyfin.androidtv.ui.settings.compat.rememberPreference
import org.jellyfin.androidtv.ui.settings.composable.SettingsColumn
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import java.util.UUID

@Composable
fun SettingsLibrariesDisplayScreen(itemId: UUID, displayPreferencesId: String) {
	val router = LocalRouter.current
	val userViewsRepository = koinInject<UserViewsRepository>()
	val item = rememberBaseItemDto(itemId)
	val libraryPreferences = rememberLibraryPreferences(displayPreferencesId) ?: return

	val allowViewSelection = item != null && userViewsRepository.allowViewSelection(item.collectionType)
	val coroutineScope = rememberCoroutineScope()
	// Bumped after resetting to the parent's settings so the values below are read again
	var resetCount by remember { mutableIntStateOf(0) }

	key(resetCount) {
		val gridDirection by rememberPreference(libraryPreferences, LibraryPreferences.gridDirection)

		SettingsColumn {
			item {
				ListSection(
					overlineContent = { Text(stringResource(R.string.pref_libraries).uppercase()) },
					headingContent = { Text(item?.name.orEmpty()) },
				)
			}

			item {
				var posterSize by rememberPreference(libraryPreferences, LibraryPreferences.posterSize)

				ListButton(
					headingContent = { Text(stringResource(R.string.lbl_image_size)) },
					captionContent = { Text(stringResource(posterSize.nameRes)) },
					onClick = {
						router.push(
							Routes.LIBRARIES_DISPLAY_IMAGE_SIZE,
							mapOf("itemId" to itemId.toString(), "displayPreferencesId" to displayPreferencesId)
						)
					},
					modifier = Modifier.focusKey(Routes.LIBRARIES_DISPLAY_IMAGE_SIZE, initialFocus = true)
				)
			}

			item {
				var imageType by rememberPreference(libraryPreferences, LibraryPreferences.imageType)

				ListButton(
					headingContent = { Text(stringResource(R.string.lbl_image_type)) },
					captionContent = { Text(stringResource(imageType.nameRes)) },
					onClick = {
						router.push(
							Routes.LIBRARIES_DISPLAY_IMAGE_TYPE,
							mapOf("itemId" to itemId.toString(), "displayPreferencesId" to displayPreferencesId)
						)
					},
					modifier = Modifier.focusKey(Routes.LIBRARIES_DISPLAY_IMAGE_TYPE)
				)
			}

			item {
				ListButton(
					headingContent = { Text(stringResource(R.string.grid_direction)) },
					captionContent = { Text(stringResource(gridDirection.nameRes)) },
					onClick = {
						router.push(
							Routes.LIBRARIES_DISPLAY_GRID,
							mapOf("itemId" to itemId.toString(), "displayPreferencesId" to displayPreferencesId)
						)
					},
					modifier = Modifier.focusKey(Routes.LIBRARIES_DISPLAY_GRID)
				)
			}

			if (gridDirection == GridDirection.VERTICAL) item {
				var fitRows by rememberPreference(libraryPreferences, LibraryPreferences.fitRows)

				ListButton(
					headingContent = { Text(stringResource(R.string.fit_rows)) },
					trailingContent = { Checkbox(checked = fitRows) },
					captionContent = { Text(stringResource(R.string.fit_rows_description)) },
					onClick = { fitRows = !fitRows },
					modifier = Modifier.focusKey("fit_rows")
				)
			}

			if (libraryPreferences.parent != null && libraryPreferences.overridesParent) item {
				ListButton(
					headingContent = { Text(stringResource(R.string.use_parent_display_settings)) },
					captionContent = { Text(stringResource(R.string.use_parent_display_settings_description)) },
					onClick = {
						coroutineScope.launch {
							libraryPreferences.resetToParent()
							resetCount++
						}
					},
					modifier = Modifier.focusKey("use_parent_display_settings")
				)
			}

			if (allowViewSelection) item {
				var enableSmartScreen by rememberPreference(libraryPreferences, LibraryPreferences.enableSmartScreen)

				ListButton(
					headingContent = { Text(stringResource(R.string.enable_smart_view)) },
					trailingContent = { Checkbox(checked = enableSmartScreen) },
					captionContent = { Text(stringResource(R.string.enable_smart_view_description)) },
					onClick = { enableSmartScreen = !enableSmartScreen },
					modifier = Modifier.focusKey("enable_smart_view")
				)
			}
		}
	}
}
