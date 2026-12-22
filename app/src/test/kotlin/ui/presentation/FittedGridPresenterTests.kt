package org.jellyfin.androidtv.ui.presentation

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.leanback.widget.Presenter
import androidx.leanback.widget.VerticalGridView
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.jellyfin.androidtv.constant.ImageType
import org.jellyfin.androidtv.ui.itemhandling.BaseItemDtoBaseRowItem
import org.jellyfin.androidtv.ui.itemhandling.BaseRowItem
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaType
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.UUID
import kotlin.random.Random

/** Lays the grid out with the real Leanback library on a simulated 1080p screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w960dp-h540dp-land-xhdpi")
class FittedGridPresenterTests {
	private class PlainPresenter : Presenter() {
		var created = 0

		override fun onCreateViewHolder(parent: ViewGroup) = ViewHolder(View(parent.context).apply {
			created++
			isFocusable = true
			isFocusableInTouchMode = true
		})

		override fun onBindViewHolder(viewHolder: ViewHolder, item: Any?) = Unit
		override fun onUnbindViewHolder(viewHolder: ViewHolder) = Unit
	}

	private val random = Random(5)
	private val cards = PlainPresenter()
	private val items = MutableObjectAdapter<BaseRowItem>(cards)
	private lateinit var grid: VerticalGridView

	private fun addItems(count: Int) = items.addAll(List(count) {
		val ratio = listOf(2.0 / 3, 1.0, 4.0 / 3, 3.0 / 2, 16.0 / 9, 6.0).random(random)
		BaseItemDtoBaseRowItem(
			BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.PHOTO, mediaType = MediaType.PHOTO, primaryImageAspectRatio = ratio),
			staticHeight = true,
		)
	})

	private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))

	private fun press(keyCode: Int) {
		grid.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
		grid.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
	}

	private fun checkVisibleRows() {
		grid.childCount shouldBeGreaterThan 0
		val children = (0 until grid.childCount).map { grid.getChildAt(it) }.sortedBy { grid.getChildAdapterPosition(it) }
		for (child in children) {
			child.left shouldBeGreaterThanOrEqual 96
			child.right shouldBeLessThanOrEqual 1920 - 96
			// Including the zoom of the focused picture
			(child.right + child.width * 0.075f).toInt() shouldBeLessThanOrEqual 1920
		}
		children.zipWithNext().forEach { (current, next) ->
			grid.getChildAdapterPosition(next) shouldBe grid.getChildAdapterPosition(current) + 1
			if (current.top == next.top) {
				next.height shouldBe current.height
				next.left shouldBeGreaterThan current.right
			} else {
				next.top shouldBeGreaterThan current.bottom
				next.left shouldBe 96
				current.right shouldBeGreaterThan 1920 / 2
			}
		}
	}

	@Before
	fun setup() {
		val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
		val root = FrameLayout(activity)
		activity.setContentView(root)

		val presenter = FittedGridPresenter()
		presenter.numberOfColumns = 11
		val holder = presenter.onCreateViewHolder(root)
		grid = holder.gridView
		root.addView(holder.view)
		addItems(100)
		presenter.configure(grid, 112, ImageType.POSTER)
		presenter.onBindViewHolder(holder, items)
		settle()
		grid.requestFocus()
		settle()
	}

	@Test
	fun `moves one row at a time and stays inside the screen`() {
		checkVisibleRows()
		val visited = mutableListOf(grid.selectedPosition)
		repeat(12) {
			press(KeyEvent.KEYCODE_DPAD_DOWN)
			settle()
			checkVisibleRows()
			grid.selectedPosition shouldBeGreaterThan visited.last()
			// No more than a row can be skipped
			(grid.selectedPosition - visited.last()) shouldBeLessThanOrEqual 22
			grid.getChildAdapterPosition(grid.findFocus()) shouldBe grid.selectedPosition
			visited.add(grid.selectedPosition)
		}

		// Going back up visits the same pictures
		for (position in visited.dropLast(1).reversed()) {
			press(KeyEvent.KEYCODE_DPAD_UP)
			settle()
			checkVisibleRows()
			grid.selectedPosition shouldBe position
		}
	}

	@Test
	fun `holding down and loading more keeps working`() {
		repeat(200) { index ->
			if (index % 10 == 0) addItems(30)
			press(KeyEvent.KEYCODE_DPAD_DOWN)
			shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
		}
		settle()
		checkVisibleRows()
		grid.getChildAdapterPosition(grid.findFocus()) shouldBe grid.selectedPosition
		grid.selectedPosition shouldBeGreaterThan 300
		// Cards are reused instead of created for each row
		println("Created ${cards.created} cards to reach item ${grid.selectedPosition}")
		cards.created shouldBeLessThanOrEqual 90
	}

	@Test
	fun `right walks through the row and items can be replaced`() {
		press(KeyEvent.KEYCODE_DPAD_DOWN)
		settle()
		val start = grid.selectedPosition
		val next = grid.findFocus().focusSearch(View.FOCUS_RIGHT)
		grid.getChildAdapterPosition(next) shouldBe start + 1

		items.clear()
		settle()
		addItems(250)
		settle()
		checkVisibleRows()

		items.removeAt(2)
		settle()
		checkVisibleRows()
	}
}
