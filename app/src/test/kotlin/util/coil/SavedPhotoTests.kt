package org.jellyfin.androidtv.util.coil

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import org.robolectric.RuntimeEnvironment
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.decode.DataSource
import coil3.disk.DiskCache
import coil3.network.CacheStrategy
import coil3.network.ConnectivityChecker
import coil3.network.NetworkClient
import coil3.network.NetworkFetcher
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.NetworkResponseBody
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.SuccessResult
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import okio.Buffer
import okio.Path.Companion.toOkioPath
import org.jellyfin.androidtv.ui.player.photo.photoPreloadRequest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Checks with the real image library that one bad answer does not keep a photo black. */
@OptIn(ExperimentalCoilApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class SavedPhotoTests {
	@get:Rule
	val folder = TemporaryFolder()

	private val context get() = RuntimeEnvironment.getApplication()
	private val diskCache by lazy { DiskCache.Builder().directory(folder.newFolder().toOkioPath()).maxSizeBytes(10_000_000).build() }
	private val url = "http://server/photo"
	private var requests = 0
	private var answer: () -> NetworkResponse = { photo() }

	private fun photo() = NetworkResponse(body = NetworkResponseBody(Buffer().also {
		Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it.outputStream())
	}))

	private fun notFound() = NetworkResponse(code = 404, body = NetworkResponseBody(Buffer().writeUtf8("Not found")))
	private fun damaged() = NetworkResponse(body = NetworkResponseBody(Buffer().writeUtf8("not a picture")))

	/** A new loader every time, like restarting the app: only the files on the device are kept. */
	private fun loader(strategy: CacheStrategy = ImagesOnlyCacheStrategy()) = ImageLoader.Builder(context)
		.diskCache(diskCache)
		.components {
			add(NetworkFetcher.Factory(
				networkClient = {
					object : NetworkClient {
						override suspend fun <T> executeRequest(request: NetworkRequest, block: suspend (NetworkResponse) -> T): T {
							requests++
							return block(answer())
						}
					}
				},
				cacheStrategy = { strategy },
				connectivityChecker = { ConnectivityChecker.ONLINE },
			))
		}
		.build()

	private fun waitFor(block: suspend () -> ImageResult): ImageResult {
		val job = CoroutineScope(Dispatchers.Default).async { block() }
		for (attempt in 0 until 1000) {
			shadowOf(Looper.getMainLooper()).idle()
			if (job.isCompleted) break
			Thread.sleep(10)
		}
		return job.getCompleted()
	}

	private fun ImageLoader.load() = waitFor { enqueue(request()).job.await() }
	private fun request() = ImageRequest.Builder(context).data(url).build()

	@Test
	fun imageLibraryKeepsNotFoundAnswers() {
		answer = ::notFound
		loader(CacheStrategy.DEFAULT).load().shouldBeInstanceOf<ErrorResult>()

		// The photo is available again, but the server is not asked
		answer = ::photo
		loader(CacheStrategy.DEFAULT).load().shouldBeInstanceOf<ErrorResult>()
		requests shouldBe 1

		// The new version recovers without clearing the cache
		loader().load().shouldBeInstanceOf<SuccessResult>()
		requests shouldBe 2

		// And keeps the photo
		loader().load().shouldBeInstanceOf<SuccessResult>()
		requests shouldBe 2
	}

	@Test
	fun doesNotKeepNewNotFoundAnswers() {
		answer = ::notFound
		loader().load().shouldBeInstanceOf<ErrorResult>()
		answer = ::photo
		loader().load().shouldBeInstanceOf<SuccessResult>()
	}

	@Test
	fun replacesDamagedCopy() {
		answer = ::damaged
		loader().load().shouldBeInstanceOf<ErrorResult>()
		answer = ::photo
		// The damaged copy is still used without a retry
		loader().load().shouldBeInstanceOf<ErrorResult>()
		requests shouldBe 1

		val loader = loader()
		waitFor { loader.loadWithRetry(request(), url) }.shouldBeInstanceOf<SuccessResult>()
		requests shouldBe 2
		loader().load().shouldBeInstanceOf<SuccessResult>()
		requests shouldBe 2
	}

	@Test
	fun givesUpAfterOneRetry() {
		answer = ::notFound
		val loader = loader()
		waitFor { loader.loadWithRetry(request(), url) }.shouldBeInstanceOf<ErrorResult>()
		requests shouldBe 2
	}

	@Test
	fun keepsPhotosThatAreOnlyDownloaded() {
		val loader = loader()
		waitFor { loader.execute(photoPreloadRequest(context, url, inMemory = false)) }.shouldBeInstanceOf<SuccessResult>()
		requests shouldBe 1
		loader.memoryCache?.size shouldBe 0L

		// Loading it into memory uses the downloaded copy
		val result = waitFor { loader.execute(photoPreloadRequest(context, url, inMemory = true)) }
		result.shouldBeInstanceOf<SuccessResult>().dataSource shouldBe DataSource.DISK
		requests shouldBe 1
	}
}
