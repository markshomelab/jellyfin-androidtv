package org.jellyfin.androidtv.ui.player.photo

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

class PhotoPreloaderTests : FunSpec({
	fun photos(vararg names: String) = names.map { PhotoPreload(it, inMemory = true) }

	/** Records what is loaded. A picture finishes loading when its name is passed to [finish]. */
	class Recorder(scope: CoroutineScope) {
		val started = mutableListOf<PhotoPreload>()
		val completed = mutableListOf<String>()
		private val gates = mutableMapOf<String, CompletableDeferred<Unit>>()

		val preloader = PhotoPreloader(scope) {
			started += it
			gates.getOrPut(it.url) { CompletableDeferred() }.await()
			completed += it.url
		}

		fun finish(vararg names: String) = names.forEach { gates.getOrPut(it) { CompletableDeferred() }.complete(Unit) }
	}

	suspend fun settle() = delay(400)

	test("Photos are loaded one at a time, nearest first") {
		runBlocking {
			val recorder = Recorder(this)
			recorder.preloader.update(photos("a", "b", "c"))
			settle()
			recorder.started shouldBe photos("a")
			recorder.finish("a", "b", "c")
			settle()
			recorder.completed shouldBe listOf("a", "b", "c")
		}
	}

	test("Moving to the next photo continues with the ones that are not loaded yet") {
		runBlocking {
			val recorder = Recorder(this)
			recorder.finish("a")
			recorder.preloader.update(photos("a", "b", "c"))
			settle()
			// "a" is on screen now while "b" is still loading
			recorder.preloader.update(photos("b", "c", "d"))
			recorder.finish("b", "c", "d")
			settle()
			recorder.started shouldBe photos("a", "b", "c", "d")
			recorder.completed shouldBe listOf("a", "b", "c", "d")
		}
	}

	test("A photo that is no longer coming up stops loading") {
		runBlocking {
			val recorder = Recorder(this)
			recorder.preloader.update(photos("a"))
			settle()
			recorder.finish("b")
			recorder.preloader.update(photos("b"))
			settle()
			recorder.completed shouldBe listOf("b")
		}
	}

	test("Skipping quickly does not load the photos in between") {
		runBlocking {
			val recorder = Recorder(this)
			recorder.finish("a", "b", "c", "d")
			recorder.preloader.update(photos("a", "b"))
			delay(50)
			recorder.preloader.update(photos("b", "c"))
			delay(50)
			recorder.preloader.update(photos("c", "d"))
			settle()
			recorder.completed shouldBe listOf("c", "d")
		}
	}

	test("A downloaded photo is loaded again when it should be ready in memory") {
		runBlocking {
			val recorder = Recorder(this)
			recorder.finish("a")
			recorder.preloader.update(listOf(PhotoPreload("a", inMemory = false)))
			settle()
			recorder.preloader.update(listOf(PhotoPreload("a", inMemory = true)))
			settle()
			recorder.started shouldBe listOf(PhotoPreload("a", inMemory = false), PhotoPreload("a", inMemory = true))
		}
	}

	test("Upcoming photos continue at the other end of the album") {
		upcomingIndexes(index = 8, step = 1, size = 10, count = 3) shouldBe listOf(9, 0, 1)
		upcomingIndexes(index = 1, step = -1, size = 10, count = 3) shouldBe listOf(0, 9, 8)
	}

	test("Upcoming photos never include the current one") {
		upcomingIndexes(index = 1, step = 1, size = 3, count = 8) shouldBe listOf(2, 0)
		upcomingIndexes(index = 0, step = 1, size = 1, count = 8).shouldBeEmpty()
		upcomingIndexes(index = -1, step = 1, size = 0, count = 8).shouldBeEmpty()
	}

	test("Photos in memory use at most half of the image cache") {
		val mb = 1024L * 1024
		photosToKeepInMemory(memoryCacheSize = 77 * mb, width = 1920, height = 1080, lowRam = false) shouldBe 3
		photosToKeepInMemory(memoryCacheSize = 77 * mb, width = 3840, height = 2160, lowRam = false) shouldBe 1
		photosToKeepInMemory(memoryCacheSize = 29 * mb, width = 1920, height = 1080, lowRam = false) shouldBe 1
		photosToKeepInMemory(memoryCacheSize = 0, width = 1920, height = 1080, lowRam = false) shouldBe 0
	}

	test("Devices with little memory keep one photo ready") {
		photosToKeepInMemory(memoryCacheSize = 77L * 1024 * 1024, width = 1280, height = 720, lowRam = true) shouldBe 1
	}
})
