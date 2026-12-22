package org.jellyfin.androidtv.util

import android.app.Activity
import android.app.Application
import android.view.FocusFinder
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StaleFocusTests {
	/** Can remove a view while the focus still points to it. */
	private class LeakyLayout(activity: Activity) : FrameLayout(activity) {
		fun drop(view: View) = detachViewFromParent(view)
	}

	private lateinit var root: ViewGroup
	private lateinit var layout: LeakyLayout
	private lateinit var screen: ViewGroup
	private lateinit var card: View

	@Before
	fun setup() {
		val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
		layout = LeakyLayout(activity)
		card = View(activity).apply { isFocusableInTouchMode = true }
		screen = FrameLayout(activity)
		screen.addView(card)
		layout.addView(screen)
		// Android only searches when there is something else to focus
		layout.addView(View(activity).apply { isFocusableInTouchMode = true })
		activity.setContentView(layout)
		root = activity.window.decorView as ViewGroup
		card.requestFocus() shouldBe true
	}

	private fun moveFocus() = FocusFinder.getInstance().findNextFocus(root, root.findFocus(), View.FOCUS_DOWN)

	@Test
	fun keepsNormalFocus() {
		root.clearStaleFocus() shouldBe false
		root.findFocus() shouldBe card
	}

	@Test
	fun clearsFocusOfRemovedView() {
		layout.drop(screen)
		// The crash from the TV
		shouldThrow<IllegalArgumentException> { moveFocus() }.isRemovedViewError() shouldBe true

		root.clearStaleFocus() shouldBe true
		root.findFocus() shouldBe null
		moveFocus()
	}

	@Test
	fun ignoresPressWhenViewIsRemovedMeanwhile() {
		root.dispatchKeyWithoutStaleFocus {
			layout.drop(screen)
			moveFocus()
			false
		} shouldBe true
		root.findFocus() shouldBe null
	}

	@Test
	fun keepsOtherErrors() {
		shouldThrow<IllegalArgumentException> { root.dispatchKeyWithoutStaleFocus { throw IllegalArgumentException("other") } }
	}
}
