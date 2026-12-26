package org.jellyfin.androidtv.ui.search

import android.content.Context
import androidx.leanback.widget.HeaderItem
import androidx.leanback.widget.ListRow
import androidx.leanback.widget.OnItemViewClickedListener
import androidx.leanback.widget.OnItemViewSelectedListener
import androidx.leanback.widget.Row
import org.jellyfin.androidtv.constant.QueryType
import org.jellyfin.androidtv.data.service.BackgroundService
import org.jellyfin.androidtv.preference.PreferencesRepository
import org.jellyfin.androidtv.ui.itemhandling.BaseItemDtoBaseRowItem
import org.jellyfin.androidtv.ui.itemhandling.BaseRowItem
import org.jellyfin.androidtv.ui.itemhandling.ItemLauncher
import org.jellyfin.androidtv.ui.itemhandling.ItemRowAdapter
import org.jellyfin.androidtv.ui.presentation.CardPresenter
import org.jellyfin.androidtv.ui.presentation.CustomListRowPresenter
import org.jellyfin.androidtv.ui.presentation.MutableObjectAdapter
import org.jellyfin.androidtv.util.sdk.compat.getFolderDisplayPreferencesId
import org.jellyfin.sdk.model.api.BaseItemDto
import java.util.UUID

class SearchFragmentDelegate(
	private val context: Context,
	private val backgroundService: BackgroundService,
	private val itemLauncher: ItemLauncher,
	private val preferencesRepository: PreferencesRepository,
) {
	val rowsAdapter = MutableObjectAdapter<Row>(CustomListRowPresenter())

	/** The folder that is searched, or null when searching the whole server. */
	var folder: BaseItemDto? = null

	/** A row on screen for the results with [labelRes]. */
	private class ResultRow(val labelRes: Int, val adapter: ItemRowAdapter, var ids: List<UUID>)

	private val resultRows = mutableListOf<ResultRow>()

	/**
	 * Show [searchResultGroups]. When they only add to the results on screen, those stay in place and keep the focus.
	 */
	fun showResults(searchResultGroups: Collection<SearchResultGroup>) {
		val groups = searchResultGroups.filter { it.items.isNotEmpty() }
		val onlyAdds = resultRows.all { row ->
			val items = groups.find { it.labelRes == row.labelRes }?.items.orEmpty()
			items.size >= row.ids.size && items.map { it.id }.subList(0, row.ids.size) == row.ids
		}
		if (!onlyAdds) {
			rowsAdapter.clear()
			resultRows.clear()
		}

		groups.forEachIndexed { index, (labelRes, baseItems) ->
			val row = resultRows.getOrNull(index)?.takeIf { it.labelRes == labelRes }
			if (row != null) {
				row.adapter.addAll(baseItems.drop(row.ids.size).map { BaseItemDtoBaseRowItem(it) })
				row.ids = baseItems.map { it.id }
				return@forEachIndexed
			}

			val adapter = ItemRowAdapter(
				context,
				baseItems.toList(),
				CardPresenter(),
				// Added below, at its own position
				null,
				QueryType.Search
			)
			val listRow = ListRow(HeaderItem(context.getString(labelRes)), adapter)
			adapter.setRow(listRow)
			adapter.Retrieve()
			resultRows.add(index, ResultRow(labelRes, adapter, baseItems.map { it.id }))
			rowsAdapter.add(index, listRow)
		}
	}

	val onItemViewClickedListener = OnItemViewClickedListener { _, item, _, row ->
		if (item !is BaseRowItem) return@OnItemViewClickedListener
		row as ListRow
		val adapter = row.adapter as ItemRowAdapter

		// Let found folders inherit the display settings of the folder that is searched, like when browsing to them
		val folderPreferencesId = folder?.displayPreferencesId
		val baseItem = item.baseItem
		if (folderPreferencesId != null && baseItem?.isFolder == true) {
			preferencesRepository.setLibraryPreferencesParent(baseItem.getFolderDisplayPreferencesId(), folderPreferencesId)
		}

		itemLauncher.launch(item as BaseRowItem?, adapter, context)
	}

	val onItemViewSelectedListener = OnItemViewSelectedListener { _, item, _, _ ->
		val baseItem = item?.let { (item as BaseRowItem).baseItem }
		if (baseItem != null) {
			backgroundService.setBackground(baseItem)
		} else {
			backgroundService.clearBackgrounds()
		}
	}
}
