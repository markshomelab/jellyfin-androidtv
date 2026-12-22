package org.jellyfin.androidtv.ui.browsing

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Divides pictures into rows that fill the available width. Pictures keep their order and shape, so the amount of pictures differs
 * per row. All pictures in a row share the same height, which is kept close to [targetHeight].
 *
 * All sizes are in pixels. The last row is not stretched when it isn't full.
 *
 * @param rowWidth Width available to a row
 * @param gap Space between two pictures in a row
 * @param targetHeight Preferred row height
 * @param maxItemWidth Widest a single picture may get, wider pictures are cropped
 * @param step Pictures start at and are as wide as a multiple of this value. The [rowWidth] and [gap] must be a multiple of it too
 */
class FittedRowPlan(
	val rowWidth: Int,
	val gap: Int,
	val targetHeight: Int,
	val maxItemWidth: Int = rowWidth,
	val step: Int = 1,
) {
	private var ratios = FloatArray(0)
	private var starts = IntArray(0)
	private var widths = IntArray(0)
	private var rows = IntArray(0)
	private val rowStarts = mutableListOf<Int>()
	private val rowHeights = mutableListOf<Int>()

	var itemCount = 0
		private set

	val rowCount get() = rowStarts.size

	/** Aspect ratio used for the picture, limited to what can be shown in a row. */
	fun ratioOf(position: Int) = ratios[position]

	/** Distance between the start of the row and the start of the picture. */
	fun startOf(position: Int) = starts[position]
	fun widthOf(position: Int) = widths[position]
	fun rowOf(position: Int) = rows[position]
	fun heightOf(position: Int) = rowHeights[rows[position]]

	fun limitRatio(ratio: Float) = ratio.coerceIn(MIN_RATIO, maxOf(MIN_RATIO, maxItemWidth.toFloat() / targetHeight))

	/**
	 * Update the plan after pictures changed, starting at position [from]. Earlier pictures must be unchanged.
	 */
	fun update(from: Int, count: Int, ratio: (position: Int) -> Float) {
		// The last picture of a row is chosen by looking at the picture after it, so the row before the change is planned again too
		val firstRow = when {
			rowCount == 0 || from <= 0 -> 0
			else -> (rows[from.coerceAtMost(itemCount - 1)] - 1).coerceAtLeast(0)
		}
		val firstPosition = if (firstRow < rowCount) rowStarts[firstRow] else 0

		if (count > ratios.size) {
			val capacity = maxOf(count, ratios.size * 2)
			ratios = ratios.copyOf(capacity)
			starts = starts.copyOf(capacity)
			widths = widths.copyOf(capacity)
			rows = rows.copyOf(capacity)
		}
		for (position in from.coerceIn(0, count) until count) ratios[position] = limitRatio(ratio(position))

		rowStarts.subList(firstRow, rowStarts.size).clear()
		rowHeights.subList(firstRow, rowHeights.size).clear()
		itemCount = count

		var position = firstPosition
		while (position < count) position = addRow(position)
	}

	/** Add a row starting at [first] and return the start of the next row. */
	private fun addRow(first: Int): Int {
		var ratioSum = 0f
		for (position in first until itemCount) {
			val size = position - first
			val heightWith = (rowWidth - gap * size) / (ratioSum + ratios[position])
			if (heightWith <= targetHeight) {
				// The row is full, end it before or after this picture depending on which is closest to the wanted height
				val heightWithout = if (size == 0) Float.MAX_VALUE else (rowWidth - gap * (size - 1)) / ratioSum
				val includeLast = heightWithout > targetHeight * MAX_STRETCH || distance(heightWith) <= distance(heightWithout)
				return if (includeLast) closeRow(first, position + 1, heightWith)
				else closeRow(first, position, heightWithout)
			}
			ratioSum += ratios[position]
		}

		return closeRow(first, itemCount, targetHeight.toFloat())
	}

	private fun distance(height: Float) = abs(ln(height / targetHeight))

	private fun closeRow(first: Int, end: Int, wantedHeight: Float): Int {
		val widestRatio = (first until end).maxOf { ratios[it] }
		val height = minOf(wantedHeight, maxItemWidth / widestRatio)

		var edge = 0f
		for (position in first until end) {
			// Round the edges instead of the widths, so rounding differences don't add up over the row
			val left = roundToStep(edge)
			edge += ratios[position] * height
			starts[position] = left + gap * (position - first)
			widths[position] = (roundToStep(edge) - left).coerceAtLeast(step)
			rows[position] = rowCount
		}
		rowStarts.add(first)
		rowHeights.add(height.roundToInt())
		return end
	}

	private fun roundToStep(value: Float) = (value / step).roundToInt() * step

	fun centerOf(position: Int) = starts[position] + widths[position] / 2

	/** Find the picture in [row] that is at (or closest to) the horizontal location [x]. */
	fun findInRow(row: Int, x: Int): Int {
		val first = rowStarts[row]
		val end = if (row + 1 < rowCount) rowStarts[row + 1] else itemCount
		return (first until end).minBy { position ->
			val start = starts[position]
			maxOf(start - x, x - (start + widths[position]), 0)
		}
	}

	companion object {
		private const val MIN_RATIO = 0.4f
		private const val MAX_STRETCH = 1.35f
	}
}
