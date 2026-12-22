package org.jellyfin.androidtv.ui.player.photo

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.request.GetItemsRequest
import java.util.UUID

class GridPhotoOrderTests : FunSpec({
	test("Photos follow the grid, skipping folders, deleted photos and photos the grid does not show") {
		val photos = List(5) { BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.PHOTO) }
		val folder = UUID.randomUUID()
		val deleted = UUID.randomUUID()
		val order = GridPhotoOrder(GetItemsRequest(), listOf(photos[3].id, folder, photos[0].id, deleted, photos[4].id, photos[1].id))

		order.sort(photos) shouldBe listOf(photos[3], photos[0], photos[4], photos[1])
	}
})
