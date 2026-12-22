package org.jellyfin.androidtv.util

import android.view.View
import android.view.ViewGroup
import timber.log.Timber

/**
 * The message of the exception Android throws when it searches the next focus from a view that is already removed.
 */
private const val REMOVED_VIEW_MESSAGE = "parameter must be a descendant of this view"

/**
 * When a key is pressed while one screen replaces another, the focus can still point to a view that was just removed.
 * Moving the focus from there crashes the app. This clears such a focus, Android then picks a new one by itself on the
 * next press of a direction key.
 *
 * @return whether the focus was cleared
 */
fun View.clearStaleFocus(): Boolean {
	var parent = this as? ViewGroup ?: return false

	while (true) {
		val child = parent.focusedChild ?: return false
		if (child.parent !== parent) {
			Timber.w("Clearing focus from removed view $child")
			parent.clearChildFocus(child)
			return true
		}
		parent = child as? ViewGroup ?: return false
	}
}

/**
 * Run [dispatch] for a key press in the window with this view as root. The key press is ignored when it fails because of
 * a focus on a removed view.
 */
inline fun View.dispatchKeyWithoutStaleFocus(dispatch: () -> Boolean): Boolean {
	clearStaleFocus()

	return try {
		dispatch()
	} catch (err: IllegalArgumentException) {
		if (!err.isRemovedViewError()) throw err
		Timber.w(err, "Ignoring key press, the focused view was removed")
		clearStaleFocus()
		true
	}
}

@PublishedApi
internal fun IllegalArgumentException.isRemovedViewError() = message == REMOVED_VIEW_MESSAGE
