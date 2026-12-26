package org.jellyfin.androidtv.ui.itemhandling

import android.app.Application
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jellyfin.androidtv.data.model.FilterOptions
import org.jellyfin.androidtv.ui.browsing.BrowseGridFragment
import org.jellyfin.androidtv.ui.browsing.BrowsingUtils
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.SortOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/** Checks that the items requested early are only used when they are what the grid asks for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EarlyPhotoGridTests {
	private val scope = CoroutineScope(SupervisorJob())
	private val album = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.PHOTO_ALBUM)
	private val result = BaseItemDtoQueryResult(items = listOf(album), totalRecordCount = 1, startIndex = 0)

	/** The request as the grid builds it from the display settings. */
	private fun gridQuery(sortBy: ItemSortBy, filters: FilterOptions = FilterOptions()) = BrowsingUtils.createBrowseGridItemsRequest(album)
		.let { setItemsFilter(it, filters.filters) }
		.let { setItemsSorting(it, BrowseGridFragment().SortOption("", sortBy, SortOrder.ASCENDING)) }
		.copy(startIndex = 0, limit = 100)

	@Test
	fun `Items are used for an album without its own sort order`(): Unit = runBlocking {
		val early = EarlyGridItems(createDefaultGridQuery(album, 100), scope) { result }

		early.takeFor(gridQuery(ItemSortBy.SORT_NAME))?.await() shouldBe result
	}

	@Test
	fun `Request is stopped for an album with its own sort order`(): Unit = runBlocking {
		val started = CompletableDeferred<Unit>()
		val stopped = CompletableDeferred<Unit>()
		val early = EarlyGridItems(createDefaultGridQuery(album, 100), scope) {
			started.complete(Unit)
			try {
				awaitCancellation()
			} finally {
				stopped.complete(Unit)
			}
		}
		withTimeout(5_000) { started.await() }

		early.takeFor(gridQuery(ItemSortBy.RANDOM)) shouldBe null
		withTimeout(5_000) { stopped.await() }
	}

	@Test
	fun `Filters and later pages are not the same request`() {
		val default = createDefaultGridQuery(album, 100)

		gridQuery(ItemSortBy.SORT_NAME, FilterOptions().apply { isFavoriteOnly = true }) shouldNotBe default
		gridQuery(ItemSortBy.SORT_NAME).copy(startIndex = 100) shouldNotBe default
	}
}
