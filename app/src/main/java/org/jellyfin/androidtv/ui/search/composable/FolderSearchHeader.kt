package org.jellyfin.androidtv.ui.search.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.ui.base.LocalTextStyle
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.search.FolderSearchStatus

/** Says which folder is searched and how far the search is. */
@Composable
fun FolderSearchHeader(
	folderName: String,
	status: FolderSearchStatus?,
) = Row(
	horizontalArrangement = Arrangement.spacedBy(24.dp),
	verticalAlignment = Alignment.CenterVertically,
	modifier = Modifier
		.fillMaxWidth()
		.padding(start = 48.dp, end = 48.dp, bottom = 8.dp),
) {
	val style = LocalTextStyle.current.copy(color = Color.White, fontSize = 16.sp)

	Text(
		text = stringResource(R.string.lbl_search_in_named_folder, folderName),
		style = style,
		maxLines = 1,
		overflow = TextOverflow.Ellipsis,
		modifier = Modifier.weight(1f),
	)

	val statusText = when (status) {
		null -> null
		is FolderSearchStatus.Searching ->
			if (status.folders > 0) stringResource(R.string.msg_folder_search_progress, status.folders)
			else stringResource(R.string.msg_folder_search_searching)
		FolderSearchStatus.NothingFound -> stringResource(R.string.msg_folder_search_nothing_found)
		is FolderSearchStatus.CutOff -> stringResource(R.string.msg_folder_search_cut_off, status.limit)
		is FolderSearchStatus.Incomplete ->
			if (status.folderName == null) stringResource(R.string.msg_folder_search_incomplete, status.failed, status.reason)
			else stringResource(R.string.msg_folder_search_unreadable_folders, status.failed, status.folderName, status.reason)
	}
	if (statusText != null) Text(
		text = statusText,
		style = style,
		maxLines = 2,
		overflow = TextOverflow.Ellipsis,
		modifier = Modifier.weight(1f, fill = false),
	)
}
