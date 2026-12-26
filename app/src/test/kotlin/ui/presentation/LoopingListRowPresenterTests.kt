package org.jellyfin.androidtv.ui.presentation

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.leanback.widget.HeaderItem
import androidx.leanback.widget.HorizontalGridView
import androidx.leanback.widget.ItemBridgeAdapter
import androidx.leanback.widget.ListRow
import androidx.leanback.widget.ListRowPresenter
import androidx.leanback.widget.OnItemViewSelectedListener
import androidx.leanback.widget.Presenter
import io.kotest.matchers.collections.shouldContainInOrder
import io.kotest.matchers.shouldBe
import org.jellyfin.androidtv.R
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** Scrolls a home row with the real Leanback library on a simulated 1080p screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w960dp-h540dp-land-xhdpi")
class LoopingListRowPresenterTests {
	private class PlainPresenter : Presenter() {
		override fun onCreateViewHolder(parent: ViewGroup) = ViewHolder(View(parent.context).apply {
			layoutParams = ViewGroup.LayoutParams(300, 400)
			isFocusable = true
			isFocusableInTouchMode = true
		})

		override fun onBindViewHolder(viewHolder: ViewHolder, item: Any?) = Unit
		override fun onUnbindViewHolder(viewHolder: ViewHolder) = Unit
	}

	private val presenter = LoopingListRowPresenter()
	private val items = MutableObjectAdapter<String>(PlainPresenter())
	private val row = ListRow(HeaderItem("Row"), items)
	private val selected = mutableListOf<Any?>()
	private lateinit var root: FrameLayout
	private lateinit var container: Presenter.ViewHolder
	private lateinit var holder: ListRowPresenter.ViewHolder
	private val grid: HorizontalGridView get() = holder.gridView

	private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))

	/** Android moves the focus itself when no view handles the key. */
	private fun hold(keyCode: Int, repeat: Int = 0) {
		if (grid.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, keyCode, repeat))) return
		val direction = if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) View.FOCUS_LEFT else View.FOCUS_RIGHT
		grid.findFocus()?.focusSearch(direction)?.requestFocus(direction)
	}

	private fun press(keyCode: Int) {
		hold(keyCode)
		grid.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
	}

	private fun right() = press(KeyEvent.KEYCODE_DPAD_RIGHT).also { settle() }
	private fun left() = press(KeyEvent.KEYCODE_DPAD_LEFT).also { settle() }

	private fun itemOf(view: View) = (grid.getChildViewHolder(view) as ItemBridgeAdapter.ViewHolder).item as String

	/** The item with the focus, which has to be the selected one. */
	private fun current(): String {
		val focus = grid.focusedChild!!
		grid.getChildAdapterPosition(focus) shouldBe grid.selectedPosition
		return itemOf(focus)
	}

	private fun visible() = List(grid.childCount) { grid.getChildAt(it) }.sortedBy { it.left }.map(::itemOf)

	private fun show(count: Int) {
		items.addAll(List(count) { "$it" })
		settle()
		grid.requestFocus()
		settle()
		current() shouldBe "0"
		selected.clear()
	}

	@Before
	fun setup() {
		val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
		activity.setTheme(R.style.Theme_Jellyfin)
		root = FrameLayout(activity)
		activity.setContentView(root)

		container = presenter.onCreateViewHolder(root)
		holder = presenter.getRowViewHolder(container) as ListRowPresenter.ViewHolder
		root.addView(container.view)
		presenter.onBindViewHolder(container, row)
		presenter.setRowViewSelected(holder, true)
		holder.onItemViewSelectedListener = OnItemViewSelectedListener { _, item, _, _ -> selected.add(item) }
		settle()
	}

	@Test
	fun `goes around to the right`() {
		show(20)
		// Looks the same as before until the end is reached
		val start = grid.focusedChild!!.left
		start shouldBe grid.paddingLeft
		visible().first() shouldBe "0"

		repeat(45) {
			right()
			current() shouldBe "${(it + 1) % 20}"
		}
		selected.map { it.toString() }.shouldContainInOrder("18", "19", "0", "1")
	}

	@Test
	fun `shows the first items next to the last one`() {
		show(20)
		repeat(19) { right() }
		visible().shouldContainInOrder("18", "19", "0", "1")
	}

	@Test
	fun `goes around to the left`() {
		show(20)
		repeat(45) {
			left()
			current() shouldBe "${(20 * 3 - 1 - it) % 20}"
		}
		selected.take(3) shouldBe listOf("19", "18", "17")
		repeat(50) { right() }
		current() shouldBe "5"
	}

	@Test
	fun `shows the first item right of the last one after going left`() {
		show(20)
		left()
		visible().shouldContainInOrder("18", "19", "0", "1")
	}

	@Test
	fun `keeps going past the repeated items`() {
		show(20)
		val end = holder.bridgeAdapter.itemCount - 1
		grid.selectedPosition = end
		settle()
		current() shouldBe "19"
		right()
		current() shouldBe "0"
		right()
		current() shouldBe "1"

		grid.selectedPosition = 0
		settle()
		left()
		current() shouldBe "19"
	}

	@Test
	fun `goes around while a button is held`() {
		show(20)
		for (key in listOf(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_LEFT)) {
			repeat(200) {
				hold(key, it)
				shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
			}
			grid.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
			settle()
			val position = current().toInt()
			right()
			current() shouldBe "${(position + 1) % 20}"
		}
		// Includes no moments without a selected item, those would clear the background
		selected.toSet() shouldBe List(20) { "$it" }.toSet()
	}

	@Test
	fun `only moves the focus in a short row`() {
		show(3)
		holder.bridgeAdapter.itemCount shouldBe 3
		left()
		current() shouldBe "2"
		right()
		current() shouldBe "0"
		repeat(3) { right() }
		current() shouldBe "0"
		visible() shouldBe listOf("0", "1", "2")
	}

	@Test
	fun `leaves a single item alone`() {
		show(1)
		left()
		current() shouldBe "0"
		right()
		current() shouldBe "0"
	}

	@Test
	fun `keeps the selected item when the items change`() {
		show(20)
		repeat(25) { right() }
		current() shouldBe "5"

		items.replaceAll(listOf("new") + List(20) { "$it" })
		settle()
		current() shouldBe "5"
		repeat(15) { right() }
		current() shouldBe "new"
		left()
		current() shouldBe "19"

		items.replaceAll(List(20) { "$it" } - "3")
		settle()
		current() shouldBe "19"
		right()
		current() shouldBe "0"
		repeat(3) { right() }
		current() shouldBe "4"

		// Same after going left, which adds items in front
		repeat(5) { left() }
		current() shouldBe "18"
		items.remove("7")
		settle()
		current() shouldBe "18"
	}

	@Test
	fun `updates every copy of a changed item`() {
		show(20)
		repeat(20) { right() }
		items.set(1, "changed")
		settle()
		visible().shouldContainInOrder("19", "0", "changed", "2")
		current() shouldBe "0"
	}

	@Test
	fun `survives losing all or most items`() {
		show(20)
		repeat(30) { right() }
		items.replaceAll(listOf("0", "1"))
		settle()
		holder.bridgeAdapter.itemCount shouldBe 2
		items.clear()
		settle()
		holder.bridgeAdapter.itemCount shouldBe 0
		right()
		left()
		items.addAll(List(30) { "$it" })
		settle()
		grid.requestFocus()
		settle()
		left()
		current() shouldBe "29"
	}

	@Test
	fun `keeps the position when the row leaves the screen`() {
		show(20)
		repeat(27) { right() }
		current() shouldBe "7"
		presenter.onUnbindViewHolder(holder)
		settle()
		// Changes are not a problem in the meantime
		items.add("20")
		presenter.onBindViewHolder(container, row)
		settle()
		grid.requestFocus()
		settle()
		current() shouldBe "7"
		repeat(14) { right() }
		current() shouldBe "0"
	}
}
