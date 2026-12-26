package org.jellyfin.androidtv.ui.search

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.jellyfin.sdk.api.client.exception.ApiClientException
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

class SearchPhotoFoldersTests : FunSpec({
	fun entry(name: String, type: BaseItemKind = BaseItemKind.PHOTO) =
		FolderSearchEntry(UUID.randomUUID(), normalizeSearchText(name), type, name.takeIf { type != BaseItemKind.PHOTO })

	fun folder(name: String) = entry(name, BaseItemKind.FOLDER)

	val groups = mapOf(
		1 to setOf(BaseItemKind.FOLDER, BaseItemKind.PHOTO_ALBUM),
		2 to setOf(BaseItemKind.PHOTO),
	)

	test("Case, accents and punctuation do not matter") {
		normalizeSearchText("  Été_2019 - Plage (São Paulo).JPG") shouldBe "ete 2019 plage sao paulo jpg"
		normalizeSearchText("***") shouldBe ""
	}

	test("Everything below the folder is found, each folder is read once") {
		val root = UUID.randomUUID()
		val trips = folder("Trips")
		val beach = folder("Beach 2019")
		val photo = entry("beach.jpg")
		val reads = ConcurrentHashMap<UUID, Int>()
		val contents = mapOf(
			root to listOf(trips),
			trips.id to listOf(beach, entry("mountain.jpg")),
			// A folder that contains the one above it must not be read forever
			beach.id to listOf(photo, trips),
		)

		val index = FolderSearchIndex(retryDelay = Duration.ZERO) { id, _ ->
			reads.merge(id, 1, Int::plus)
			contents.getValue(id)
		}
		index.build(root, "Root")

		val matches = FolderSearchMatches("BEACH", groups, limit = 10)
		matches.add(index.entriesFrom(0))
		matches.ids shouldBe mapOf(1 to listOf(beach.id), 2 to listOf(photo.id))
		reads.values.toSet() shouldBe setOf(1)
		index.progress.value shouldBe FolderSearchIndex.Progress(folders = 3, failed = 0, finished = true)
	}

	test("A folder that can not be read is skipped and reported") {
		val root = UUID.randomUUID()
		val broken = folder("Broken")
		val working = folder("Working")
		val photo = entry("photo.jpg")

		val index = FolderSearchIndex(retryDelay = Duration.ZERO) { id, _ ->
			when (id) {
				root -> listOf(broken, working)
				working.id -> listOf(photo)
				else -> throw ApiClientException("busy")
			}
		}
		index.build(root, "Root")

		index.entriesFrom(0) shouldContainExactlyInAnyOrder listOf(broken, working, photo)
		val progress = index.progress.value
		progress.folders shouldBe 2
		progress.failed shouldBe 1
		progress.failedFolder shouldBe "Broken"
		progress.error?.message shouldBe "busy"
		progress.finished shouldBe true
	}

	test("A folder that fails at first is read later, with everything below it") {
		val root = UUID.randomUUID()
		val album = folder("Album")
		val photo = entry("photo.jpg")
		var failures = 2

		val index = FolderSearchIndex(retryDelay = Duration.ZERO) { id, _ ->
			when (id) {
				root -> if (failures-- > 0) throw ApiClientException("busy") else listOf(album)
				else -> listOf(photo)
			}
		}
		index.build(root, "Root")

		index.entriesFrom(0) shouldBe listOf(album, photo)
		index.progress.value shouldBe FolderSearchIndex.Progress(folders = 2, finished = true)
	}

	test("A folder that keeps failing is asked for in another way") {
		val root = UUID.randomUUID()
		val photo = entry("photo.jpg")

		val index = FolderSearchIndex(retryDelay = Duration.ZERO) { _, isRetry ->
			if (isRetry) listOf(photo) else throw ApiClientException("unknown item")
		}
		index.build(root, "Root")

		index.entriesFrom(0) shouldBe listOf(photo)
		index.progress.value shouldBe FolderSearchIndex.Progress(folders = 1, finished = true)
	}

	test("A later search only reads the folders that failed") {
		val root = UUID.randomUUID()
		val broken = folder("Broken")
		val photo = entry("photo.jpg")
		val reads = mutableListOf<UUID>()
		var works = false

		val index = FolderSearchIndex(retryDelay = Duration.ZERO) { id, _ ->
			reads += id
			when {
				id == root -> listOf(broken)
				works -> listOf(photo)
				else -> throw ApiClientException("busy")
			}
		}
		index.reopen() shouldBe false
		index.build(root, "Root")
		index.progress.value.failed shouldBe 1

		reads.clear()
		works = true
		index.reopen() shouldBe true
		index.progress.value.finished shouldBe false
		index.retryFailed()

		reads shouldBe listOf(broken.id)
		index.entriesFrom(0) shouldBe listOf(broken, photo)
		index.progress.value shouldBe FolderSearchIndex.Progress(folders = 2, finished = true)
		index.reopen() shouldBe false
	}

	test("A photo library is not searched for films and music") {
		librarySearchGroups(CollectionType.HOMEVIDEOS).values.flatten() shouldContainExactlyInAnyOrder
			listOf(BaseItemKind.FOLDER, BaseItemKind.PHOTO_ALBUM, BaseItemKind.PHOTO, BaseItemKind.VIDEO)
	}

	test("Later matches are added after earlier ones, up to the limit") {
		val photos = List(5) { entry("photo $it") }
		val matches = FolderSearchMatches("photo", groups, limit = 3)

		matches.add(photos.take(2))
		matches.ids.getValue(2) shouldBe photos.take(2).map { it.id }
		matches.add(photos.subList(2, 3))
		matches.cutOff shouldBe false
		matches.add(photos.drop(3))
		matches.cutOff shouldBe true
		matches.ids.getValue(2) shouldBe photos.take(3).map { it.id }
	}

	test("A search without letters or digits finds nothing") {
		val matches = FolderSearchMatches("!?", groups, limit = 3)
		matches.add(listOf(entry("photo")))
		matches.ids.values.flatten().shouldBeEmpty()
	}
})
