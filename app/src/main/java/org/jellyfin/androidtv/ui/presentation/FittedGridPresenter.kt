package org.jellyfin.androidtv.ui.presentation

import android.annotation.SuppressLint
import android.graphics.Rect
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import androidx.leanback.widget.FacetProvider
import androidx.leanback.widget.FocusHighlight
import androidx.leanback.widget.FocusHighlightHelper
import androidx.leanback.widget.ItemBridgeAdapter
import androidx.leanback.widget.LeanbackSpanSizeLookup
import androidx.leanback.widget.ObjectAdapter
import androidx.leanback.widget.Presenter
import androidx.leanback.widget.VerticalGridPresenter
import androidx.leanback.widget.VerticalGridView
import androidx.recyclerview.widget.RecyclerView
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.constant.ImageType
import org.jellyfin.androidtv.ui.browsing.FittedRowPlan
import org.jellyfin.androidtv.ui.itemhandling.BaseRowItem
import kotlin.math.roundToInt

/**
 * A vertical grid where each row holds as many pictures as fit the width of the screen, based on the shape of the pictures.
 *
 * The leanback grid gets many narrow columns and each picture spans the columns it needs, see [FittedRowPlan] for the calculation.
 */
class FittedGridPresenter : VerticalGridPresenter(FocusHighlight.ZOOM_FACTOR_LARGE, false) {
	private var layout: FittedGridLayout? = null

	/**
	 * Size the rows and spacing of the [gridView]. Must be called before an adapter is bound.
	 *
	 * @param cardHeight Preferred height of a row in dp
	 */
	// The extra layout space has no public alternative in Leanback
	@SuppressLint("RestrictedApi")
	fun configure(gridView: VerticalGridView, cardHeight: Int, imageType: ImageType) {
		layout?.release()

		val resources = gridView.resources
		val density = resources.displayMetrics.density
		val targetHeight = (cardHeight * density).roundToInt()
		val gap = roundToColumns(maxOf(targetHeight * GAP_PCT, MIN_GAP_DP * density))
		// Half of the gap is added to both sides of a picture
		val halfGap = gap / 2
		val screenWidth = resources.displayMetrics.widthPixels
		val rowWidth = roundToColumns(screenWidth - SIDE_PADDING_DP * density * 2)
		val sidePadding = (screenWidth - rowWidth) / 2

		// The focused picture grows in all directions, limit the width so it stays inside the padding
		val growth = (resources.getFraction(R.fraction.card_scale_focus, 1, 1) - 1f).coerceAtLeast(0.01f)
		val maxItemWidth = (sidePadding * 2 / growth).toInt().coerceAtMost(rowWidth)

		val plan = FittedRowPlan(rowWidth, gap, targetHeight, maxItemWidth, COLUMN_WIDTH)

		gridView.setNumColumns((rowWidth + gap) / COLUMN_WIDTH)
		gridView.setColumnWidth(COLUMN_WIDTH)
		gridView.horizontalSpacing = 0
		gridView.verticalSpacing = gap
		val verticalPadding = (targetHeight * growth).roundToInt()
		gridView.setPadding(sidePadding - halfGap, verticalPadding, sidePadding - halfGap, verticalPadding)
		// Keep the next row ready so moving down doesn't need to wait for it
		gridView.extraLayoutSpace = targetHeight + gap
		// A row can have a lot more pictures than the 5 views that are kept for reuse by default, creating views is slow
		gridView.recycledViewPool.setMaxRecycledViews(0, MAX_RECYCLED_VIEWS)
		while (gridView.itemDecorationCount > 0) gridView.removeItemDecorationAt(0)
		gridView.addItemDecoration(object : RecyclerView.ItemDecoration() {
			override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) =
				outRect.set(halfGap, 0, halfGap, 0)
		})

		layout = FittedGridLayout(gridView, plan, imageType)
	}

	override fun onBindViewHolder(viewHolder: Presenter.ViewHolder, item: Any?) {
		val layout = checkNotNull(layout) { "configure() must be called before binding" }
		layout.bind(item as ObjectAdapter?)
	}

	override fun onUnbindViewHolder(viewHolder: Presenter.ViewHolder) {
		layout?.release()
	}

	private fun roundToColumns(value: Float) = (value / COLUMN_WIDTH).roundToInt() * COLUMN_WIDTH

	private inner class FittedGridLayout(
		private val gridView: VerticalGridView,
		private val plan: FittedRowPlan,
		private val imageType: ImageType,
	) {
		private var adapter: ObjectAdapter? = null
		private val bridge = FittedBridgeAdapter()

		// First position that changed since the plan was updated
		private var changedFrom = Int.MAX_VALUE

		// Remember the horizontal location while moving up and down, so moving back ends at the same picture
		private var lastTarget = RecyclerView.NO_POSITION
		private var lastX = 0

		private val updateSizes = Runnable {
			for (index in 0 until gridView.childCount) {
				val view = gridView.getChildAt(index)
				applySize(view, gridView.getChildAdapterPosition(view))
			}
		}

		private val observer = object : ObjectAdapter.DataObserver() {
			override fun onChanged() = changed(0)
			override fun onItemRangeInserted(positionStart: Int, itemCount: Int) = changed(positionStart)
			override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) = changed(positionStart)
			override fun onItemMoved(fromPosition: Int, toPosition: Int) = changed(minOf(fromPosition, toPosition))
			override fun onItemRangeChanged(positionStart: Int, itemCount: Int) {
				// Refreshed items normally keep their shape
				val end = minOf(positionStart + itemCount, plan.itemCount, changedFrom)
				val firstDifferent = (positionStart until end).firstOrNull { plan.limitRatio(getRatio(it)) != plan.ratioOf(it) }
				if (firstDifferent != null) changed(firstDifferent)
			}

			override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) =
				onItemRangeChanged(positionStart, itemCount)
		}

		init {
			FocusHighlightHelper.setupBrowseItemFocusHighlight(bridge, focusZoomFactor, isFocusDimmerUsed)
			gridView.setOnKeyInterceptListener(::moveBetweenRows)
		}

		fun bind(newAdapter: ObjectAdapter?) {
			release()
			adapter = newAdapter
			newAdapter?.registerObserver(observer)
			changedFrom = 0
			bridge.setAdapter(newAdapter)
			gridView.adapter = bridge
		}

		fun release() {
			gridView.removeCallbacks(updateSizes)
			adapter?.unregisterObserver(observer)
			adapter = null
			bridge.setAdapter(null)
			gridView.adapter = null
		}

		private fun changed(position: Int) {
			// The adapter may notify before its items are updated, so the plan is updated when it's used
			changedFrom = minOf(changedFrom, position)
			// The last row can get new sizes when more items are added after it
			gridView.removeCallbacks(updateSizes)
			gridView.post(updateSizes)
		}

		private fun getRatio(position: Int) =
			(adapter?.get(position) as? BaseRowItem)?.getCardAspectRatio(imageType, true) ?: 1f

		private fun updatedPlan(): FittedRowPlan {
			if (changedFrom != Int.MAX_VALUE) {
				plan.update(changedFrom, adapter?.size() ?: 0, ::getRatio)
				changedFrom = Int.MAX_VALUE
			}
			return plan
		}

		private fun applySize(view: View, position: Int) {
			val plan = updatedPlan()
			if (position !in 0 until plan.itemCount) return

			val width = plan.widthOf(position)
			val height = plan.heightOf(position)
			val params = view.layoutParams
			if (params == null) {
				view.layoutParams = RecyclerView.LayoutParams(width, height)
			} else if (params.width != width || params.height != height) {
				params.width = width
				params.height = height
				view.requestLayout()
			}
		}

		/**
		 * Leanback looks for a picture in the exact same column when moving to a row that isn't visible yet, which rarely exists when
		 * all rows are different. Choose the closest picture in the next row instead.
		 */
		private fun moveBetweenRows(event: KeyEvent): Boolean {
			val rowOffset = when (event.keyCode) {
				KeyEvent.KEYCODE_DPAD_UP -> -1
				KeyEvent.KEYCODE_DPAD_DOWN -> 1
				else -> return false
			}
			if (event.action != KeyEvent.ACTION_DOWN) return false

			val plan = updatedPlan()
			val position = gridView.selectedPosition
			if (position !in 0 until plan.itemCount) return false

			val row = plan.rowOf(position) + rowOffset
			// Leave the grid at the top, there is nothing to move to below it
			if (row < 0) return false
			if (row >= plan.rowCount) return true

			if (position != lastTarget) lastX = plan.centerOf(position)
			lastTarget = plan.findInRow(row, lastX)
			gridView.setSelectedPositionSmooth(lastTarget)
			val direction = if (rowOffset < 0) View.FOCUS_UP else View.FOCUS_DOWN
			gridView.playSoundEffect(SoundEffectConstants.getContantForFocusDirection(direction))
			return true
		}

		private inner class FittedBridgeAdapter : ItemBridgeAdapter(), FacetProvider {
			private val spanSizeLookup = object : LeanbackSpanSizeLookup() {
				override fun getSpanSize(position: Int): Int {
					val plan = updatedPlan()
					return if (position in 0 until plan.itemCount) (plan.widthOf(position) + plan.gap) / COLUMN_WIDTH else FILL_ALL_SPANS
				}

				override fun getSpanIndex(position: Int, spanCount: Int): Int {
					val plan = updatedPlan()
					return if (position in 0 until plan.itemCount) plan.startOf(position) / COLUMN_WIDTH else 0
				}

				override fun getSpanGroupIndex(adapterPosition: Int, spanCount: Int): Int {
					val plan = updatedPlan()
					// Removed items can be requested while animating, give them their own row
					return if (adapterPosition in 0 until plan.itemCount) plan.rowOf(adapterPosition)
					else plan.rowCount + maxOf(adapterPosition - plan.itemCount, 0)
				}
			}

			override fun getFacet(facetClass: Class<*>): Any? =
				if (facetClass == LeanbackSpanSizeLookup::class.java) spanSizeLookup else null

			override fun onBind(viewHolder: ItemBridgeAdapter.ViewHolder) {
				applySize(viewHolder.itemView, viewHolder.bindingAdapterPosition)
				viewHolder.viewHolder.view.setOnClickListener {
					onItemViewClickedListener?.onItemClicked(viewHolder.viewHolder, viewHolder.item, null, null)
				}
			}

			override fun onUnbind(viewHolder: ItemBridgeAdapter.ViewHolder) {
				viewHolder.viewHolder.view.setOnClickListener(null)
			}

			override fun onAttachedToWindow(viewHolder: ItemBridgeAdapter.ViewHolder) {
				viewHolder.itemView.isActivated = true
			}
		}
	}

	companion object {
		/** Width of a grid column in pixels. Pictures are cropped by at most this amount to line up with the columns. */
		private const val COLUMN_WIDTH = 4
		private const val MAX_RECYCLED_VIEWS = 40
		private const val SIDE_PADDING_DP = 48
		private const val MIN_GAP_DP = 6
		private const val GAP_PCT = 0.08f
	}
}
