package org.jellyfin.androidtv.ui.browsing

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.jellyfin.sdk.api.client.exception.ApiClientException
import org.jellyfin.sdk.model.api.MediaType
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class ShufflePhotoFoldersTests : FunSpec({
	fun photo() = UUID.randomUUID() to MediaType.PHOTO

	test("Every folder is searched when there are more than 5000") {
		val root = UUID.randomUUID()
		val albums = List(12_000) { UUID.randomUUID() }.associateWith { listOf(photo()) }
		// 120 folders with 100 albums each
		val folders = albums.keys.chunked(100).associateBy { UUID.randomUUID() }
		val found = AtomicInteger()

		val (ids, onlyVideos) = walkFolders(root, found) { id ->
			when (id) {
				root -> folders.keys.toList() to emptyList()
				in folders -> folders.getValue(id) to emptyList()
				else -> emptyList<UUID>() to albums.getValue(id)
			}
		}

		ids shouldContainExactlyInAnyOrder albums.values.flatten().map { it.first }
		found.get() shouldBe 12_000
		onlyVideos shouldBe false
	}

	test("Folders that contain each other are searched once") {
		val root = UUID.randomUUID()
		val child = UUID.randomUUID()
		val photos = mapOf(root to photo(), child to photo())

		val (ids, _) = walkFolders(root, AtomicInteger()) { id -> listOf(root, child) to listOf(photos.getValue(id)) }

		ids shouldContainExactlyInAnyOrder photos.values.map { it.first }
	}

	test("A folder that fails is tried once more") {
		val root = UUID.randomUUID()
		val photo = photo()
		val attempts = ConcurrentHashMap<UUID, Int>()

		val (ids, _) = walkFolders(root, AtomicInteger()) { id ->
			if (attempts.merge(id, 1, Int::plus) == 1) throw ApiClientException("busy")
			emptyList<UUID>() to listOf(photo)
		}
		ids shouldBe listOf(photo.first)

		shouldThrow<ApiClientException> {
			walkFolders(root, AtomicInteger()) { throw ApiClientException("down") }
		}
	}
})
