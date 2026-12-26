package org.jellyfin.androidtv.ui.presentation

import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.HorizontalGridView
import androidx.leanback.widget.ListRow
import androidx.leanback.widget.Row
import androidx.leanback.widget.RowPresenter
import androidx.recyclerview.widget.RecyclerView
import java.util.WeakHashMap

/**
 * Rows that continue with their first item after the last one, and the other way around.
 *
 * Rows wider than the screen repeat their items so they keep scrolling in the same direction. In shorter rows, where a
 * repeated item would be visible twice, only the focus moves to the other end.
 */
class LoopingListRowPresenter : PositionableListRowPresenter() {
	private val loops = WeakHashMap<RowPresenter.ViewHolder, RowLoop>()

	// Positions in the source of a row, because the positions in the view depend on the current repeats
	private val lastPositions = WeakHashMap<Row, Int>()

	override fun createRowViewHolder(parent: ViewGroup): RowPresenter.ViewHolder = super.createRowViewHolder(parent).also { holder ->
		// Leanback would restore the position in the view, see lastPositions
		(holder as ViewHolder).gridView.isSaveEnabled = false
	}

	override fun onBindRowViewHolder(holder: RowPresenter.ViewHolder, item: Any) {
		super.onBindRowViewHolder(holder, item)
		if (holder !is ViewHolder || item !is ListRow) return

		loops.remove(holder)?.release()
		val loop = RowLoop(holder.gridView, item)
		holder.bridgeAdapter.setAdapter(loop.adapter)
		lastPositions[item]?.let { holder.gridView.selectedPosition = it }
		loops[holder] = loop
	}

	override fun onUnbindRowViewHolder(holder: RowPresenter.ViewHolder) {
		loops.remove(holder)?.let { loop ->
			loop.sourcePosition?.let { lastPositions[loop.row] = it }
			loop.release()
		}
		super.onUnbindRowViewHolder(holder)
	}

	private class RowLoop(
		private val grid: HorizontalGridView,
		val row: ListRow,
	) : BaseGridView.OnLayoutCompletedListener, BaseGridView.OnKeyInterceptListener {
		val adapter = LoopingObjectAdapter(row.adapter) { grid.selectedPosition }

		private val startLoop = Runnable {
			if (canChange && !adapter.isLooping && isWiderThanScreen()) adapter.repeatAfter()
		}

		/** Positions are only reliable when the view has processed all changes. */
		private val canChange get() = !grid.isComputingLayout && !grid.hasPendingAdapterUpdates()

		val sourcePosition get() = grid.selectedPosition.takeIf { it >= 0 && adapter.sourceSize > 0 }?.let { it % adapter.sourceSize }

		init {
			grid.addOnLayoutCompletedListener(this)
			grid.setOnKeyInterceptListener(this)
		}

		fun release() {
			grid.removeCallbacks(startLoop)
			grid.removeOnLayoutCompletedListener(this)
			grid.setOnKeyInterceptListener(null)
			adapter.release()
		}

		override fun onLayoutCompleted(state: RecyclerView.State) {
			if (adapter.isLooping || adapter.sourceSize < 2) return
			// The items can't be changed during a layout
			grid.removeCallbacks(startLoop)
			grid.post(startLoop)
		}

		override fun onInterceptKeyEvent(event: KeyEvent): Boolean {
			if (event.action != KeyEvent.ACTION_DOWN) return false

			val isRtl = grid.layoutDirection == View.LAYOUT_DIRECTION_RTL
			return when (event.keyCode) {
				KeyEvent.KEYCODE_DPAD_LEFT -> if (isRtl) moveForward() else moveBackward()
				KeyEvent.KEYCODE_DPAD_RIGHT -> if (isRtl) moveBackward() else moveForward()
				else -> false
			}
		}

		/** @return whether the end was reached and the selection moved to the first item */
		private fun moveForward(): Boolean {
			val last = adapter.size() - 1
			if (last < 1 || !canChange || grid.selectedPosition != last) return false

			if (isWiderThanScreen() && adapter.repeatAfter() > 0) select(last + 1)
			else select(0)
			return true
		}

		/** @return whether the start was reached and the selection moved to the last item */
		private fun moveBackward(): Boolean {
			val last = adapter.size() - 1
			if (last < 1 || !canChange || grid.selectedPosition != 0) return false

			val added = if (isWiderThanScreen()) adapter.repeatBefore() else 0
			select(if (added > 0) added - 1 else last)
			return true
		}

		private fun select(position: Int) {
			// With a layout requested Leanback uses the position as is, instead of moving it along with the added items
			if (grid.hasPendingAdapterUpdates()) grid.requestLayout()
			grid.selectedPosition = position
		}

		private fun isWiderThanScreen(): Boolean {
			// The layout manager leaves out removed items that are still fading out
			val layoutManager = grid.layoutManager ?: return false
			val children = List(layoutManager.childCount) { layoutManager.getChildAt(it) }.filterNotNull()
			if (children.isEmpty()) return false
			return children.size < adapter.sourceSize || children.maxOf { it.right } - children.minOf { it.left } > grid.width
		}
	}
}
