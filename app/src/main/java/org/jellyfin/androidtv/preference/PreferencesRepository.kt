package org.jellyfin.androidtv.preference

import kotlinx.coroutines.runBlocking
import org.jellyfin.sdk.api.client.ApiClient

/**
 * Repository to access special preference stores.
 */
class PreferencesRepository(
	private val api: ApiClient,
	private val liveTvPreferences: LiveTvPreferences,
	private val userSettingPreferences: UserSettingPreferences,
) {
	private val libraryPreferences = mutableMapOf<String, LibraryPreferences>()

	// Child display preferences id -> id of the folder it was last opened from
	private val libraryPreferencesParents = mutableMapOf<String, String>()

	/**
	 * Remember that the folder with [childId] was opened from the folder with [parentId], so the child's grid display
	 * settings (image size, image type, grid direction) fall back to the parent's when it has none of its own.
	 */
	fun setLibraryPreferencesParent(childId: String, parentId: String) {
		if (childId == parentId) return
		libraryPreferencesParents[childId] = parentId
		libraryPreferences[childId]?.let { linkParent(childId, it) }
	}

	private fun linkParent(id: String, store: LibraryPreferences) {
		val parentId = libraryPreferencesParents[id] ?: return
		store.parent = libraryPreferences[parentId]
	}

	/** Whether the preferences are loaded already, so [getLibraryPreferences] returns without waiting for the server. */
	fun hasLibraryPreferences(preferencesId: String) = libraryPreferences[preferencesId]?.shouldUpdate == false

	// FIXME: Remove the blocking API when the remaining callers support suspension.
	fun getLibraryPreferences(preferencesId: String): LibraryPreferences = runBlocking {
		loadLibraryPreferences(preferencesId)
	}

	suspend fun loadLibraryPreferences(preferencesId: String): LibraryPreferences {
		val store = libraryPreferences[preferencesId] ?: LibraryPreferences(preferencesId, api)

		libraryPreferences[preferencesId] = store
		linkParent(preferencesId, store)

		if (store.shouldUpdate) store.update()

		return store
	}

	suspend fun onSessionChanged() {
		// Note: Do not run parallel as the server can't deal with that
		// Relevant server issue: https://github.com/jellyfin/jellyfin/issues/5261
		liveTvPreferences.update()
		userSettingPreferences.update()

		libraryPreferences.clear()
		libraryPreferencesParents.clear()
	}
}
