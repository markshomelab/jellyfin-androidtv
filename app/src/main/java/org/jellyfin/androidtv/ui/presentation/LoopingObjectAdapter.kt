package org.jellyfin.androidtv.ui.presentation

import androidx.leanback.widget.ObjectAdapter

/**
 * Shows the items of [source] and can repeat them on either side, so a row can be scrolled past its last or first item.
 *
 * Starts without repeats. When items are added to or removed from the [source] the repeats are taken away again, only the
 * items around the position returned by [getSelectedPosition] stay.
 */
class LoopingObjectAdapter(
	private val source: ObjectAdapter,
	private val getSelectedPosition: () -> Int,
) : ObjectAdapter(source.presenterSelector) {
	companion object {
		/** The minimum amount of items to add per side, more are added when the end is reached. */
		const val MIN_REPEATED_ITEMS = 500
	}

	/** Size of the source according to its last notification, the source itself can already be a step further. */
	var sourceSize = source.size()
		private set

	private var before = 0
	private var after = 0

	/** Whether all changes in the source have been passed on. */
	private val inSync get() = sourceSize == source.size()

	val isLooping get() = before > 0 || after > 0

	private val observer = object : DataObserver() {
		override fun onChanged() {
			before = 0
			after = 0
			sourceSize = source.size()
			notifyChanged()
		}

		override fun onItemRangeChanged(positionStart: Int, itemCount: Int) = onItemRangeChanged(positionStart, itemCount, null)

		override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) {
			if (sourceSize == 0) return

			val total = before + sourceSize + after
			if (itemCount == sourceSize) notifyItemRangeChanged(0, total, payload)
			else for (start in 0 until total step sourceSize) notifyItemRangeChanged(start + positionStart, itemCount, payload)
		}

		override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
			removeRepeats()
			sourceSize += itemCount
			notifyItemRangeInserted(positionStart, itemCount)
		}

		override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) {
			removeRepeats()
			sourceSize -= itemCount
			notifyItemRangeRemoved(positionStart, itemCount)
		}

		override fun onItemMoved(fromPosition: Int, toPosition: Int) {
			removeRepeats()
			notifyItemMoved(fromPosition, toPosition)
		}
	}

	init {
		source.registerObserver(observer)
	}

	/** Stop following the source. */
	fun release() = source.unregisterObserver(observer)

	override fun size(): Int = before + source.size() + after

	override fun get(position: Int): Any? {
		val size = source.size()
		return if (size == 0) null else source.get(position % size)
	}

	/** @return the amount of added items */
	fun repeatAfter(): Int = repeatedItems().also { count ->
		if (count == 0) return@also
		val end = size()
		after += count
		notifyItemRangeInserted(end, count)
	}

	/** @return the amount of added items, all existing positions move up by this amount */
	fun repeatBefore(): Int = repeatedItems().also { count ->
		if (count == 0) return@also
		before += count
		notifyItemRangeInserted(0, count)
	}

	/** Always a multiple of the source size, so that every position modulo the source size is a position in the source. */
	private fun repeatedItems(): Int {
		if (sourceSize == 0 || !inSync) return 0
		return (MIN_REPEATED_ITEMS + sourceSize - 1) / sourceSize * sourceSize
	}

	private fun removeRepeats() {
		if (!isLooping) return

		val total = before + sourceSize + after
		val selected = getSelectedPosition().coerceIn(0, total - 1)
		val start = selected - selected % sourceSize
		val end = start + sourceSize
		before = 0
		after = 0
		if (end < total) notifyItemRangeRemoved(end, total - end)
		if (start > 0) notifyItemRangeRemoved(0, start)
	}
}
