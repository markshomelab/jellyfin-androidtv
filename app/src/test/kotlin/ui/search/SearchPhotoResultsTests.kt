package org.jellyfin.androidtv.ui.search

import android.app.Application
import android.os.Looper
import io.kotest.matchers.shouldBe
import org.jellyfin.androidtv.R
import org.jellyfin.sdk.api.client.exception.ApiClientException
import org.jellyfin.sdk.api.client.exception.TimeoutException
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.UUID

/** Checks a whole search in a folder, with a server that is not real. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SearchPhotoResultsTests {
	private val library = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.COLLECTION_FOLDER, collectionType = CollectionType.HOMEVIDEOS)
	private val album = BaseItemDto(id = UUID.randomUUID(), name = "Album", type = BaseItemKind.PHOTO_ALBUM)

	private inner class Server(photoCount: Int) : SearchRepository {
		val photos = List(photoCount) { BaseItemDto(id = UUID.randomUUID(), name = "photo $it", type = BaseItemKind.PHOTO) }
		var videoError: ApiClientException? = null
		var gone = emptySet<UUID>()

		override suspend fun search(searchTerm: String, itemTypes: Collection<BaseItemKind>) = error("Not a folder search")

		override suspend fun searchLibrary(libraryId: UUID, searchTerm: String, itemTypes: Collection<BaseItemKind>, limit: Int) = when {
			BaseItemKind.PHOTO in itemTypes -> Result.success(photos.take(limit))
			BaseItemKind.VIDEO in itemTypes && videoError != null -> Result.failure(videoError!!)
			else -> Result.success(emptyList())
		}

		override suspend fun listFolder(folderId: UUID, separately: Boolean) =
			photos.map { FolderSearchEntry(it.id, normalizeSearchText(it.name.orEmpty()), it.type) }

		override suspend fun getItems(ids: List<UUID>, itemTypes: Collection<BaseItemKind>): Result<List<BaseItemDto>> {
			val byId = photos.associateBy { it.id }
			return Result.success(ids.filterNot { it in gone }.map { byId.getValue(it) })
		}
	}

	private fun search(server: Server, folder: BaseItemDto, limit: Int = SearchViewModel.FOLDER_SEARCH_LIMIT): SearchViewModel {
		val viewModel = SearchViewModel(server, limit)
		viewModel.setFolder(folder)
		viewModel.searchImmediately("photo")
		for (attempt in 0 until 500) {
			shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
			val status = viewModel.folderSearchStatus.value
			if (attempt > 20 && status !is FolderSearchStatus.Searching) break
			Thread.sleep(5)
		}
		return viewModel
	}

	private val SearchViewModel.photos get() = searchResultsFlow.value.single { it.labelRes == R.string.photos }.items.toList()

	@Test
	fun `All results are shown in order below the limit`() = listOf(library, album).forEach { folder ->
		val server = Server(450)
		val viewModel = search(server, folder)
		viewModel.photos shouldBe server.photos
		viewModel.folderSearchStatus.value shouldBe null
	}

	@Test
	fun `The screen says when results are cut off`() = listOf(library, album).forEach { folder ->
		val server = Server(501)
		val viewModel = search(server, folder)
		viewModel.photos shouldBe server.photos.take(500)
		viewModel.folderSearchStatus.value shouldBe FolderSearchStatus.CutOff(500)
	}

	@Test
	fun `Devices with little memory show fewer results`() = listOf(library, album).forEach { folder ->
		val server = Server(450)
		val viewModel = search(server, folder, SearchViewModel.FOLDER_SEARCH_LIMIT_LOW_RAM)
		viewModel.photos shouldBe server.photos.take(200)
		viewModel.folderSearchStatus.value shouldBe FolderSearchStatus.CutOff(200)
	}

	@Test
	fun `Items that no longer exist do not keep the search going`() {
		val server = Server(150)
		server.gone = setOf(server.photos[3].id)
		val viewModel = search(server, album)
		viewModel.photos shouldBe server.photos - server.photos[3]
		viewModel.folderSearchStatus.value shouldBe null
	}

	@Test
	fun `Photos are shown when the search for videos is too slow`() {
		val server = Server(5)
		server.videoError = TimeoutException("too slow")
		val viewModel = search(server, library)
		viewModel.photos shouldBe server.photos
		viewModel.folderSearchStatus.value shouldBe FolderSearchStatus.Incomplete(1, "Timeout")
	}
}
