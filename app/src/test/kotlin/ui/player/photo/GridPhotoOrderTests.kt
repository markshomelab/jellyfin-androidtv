package org.jellyfin.androidtv.ui.player.photo

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaType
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

	test("Videos keep their place between the photos of the grid") {
		val photos = List(2) { BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.PHOTO) }
		val video = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.VIDEO)
		val order = GridPhotoOrder(GetItemsRequest(), listOf(photos[1].id, video.id, photos[0].id))

		order.sort(photos + video) shouldBe listOf(photos[1], video, photos[0])
	}

	test("Pause stops a video, also outside a slideshow") {
		val photo = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.PHOTO, mediaType = MediaType.PHOTO)
		val video = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.VIDEO, mediaType = MediaType.VIDEO)

		isPhotoPlayerPlaying(presentationActive = true, photo, pausedClip = null, finishedClip = null) shouldBe true
		isPhotoPlayerPlaying(presentationActive = false, photo, pausedClip = null, finishedClip = null) shouldBe false
		isPhotoPlayerPlaying(presentationActive = false, video, pausedClip = null, finishedClip = null) shouldBe true
		isPhotoPlayerPlaying(presentationActive = false, video, pausedClip = video.id, finishedClip = null) shouldBe false
		isPhotoPlayerPlaying(presentationActive = false, video, pausedClip = null, finishedClip = video.id) shouldBe false
	}
})
