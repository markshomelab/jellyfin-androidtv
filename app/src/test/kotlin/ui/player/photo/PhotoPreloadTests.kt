package org.jellyfin.androidtv.ui.player.photo

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.ImageView
import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.SuccessResult
import coil3.request.target
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import okio.Buffer
import okio.FileSystem
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Checks with the real image library that a preloaded photo is not downloaded again when it is shown. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w960dp-h540dp-land-xhdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class PhotoPreloadTests {
	private var downloads = 0

	private fun load(loader: ImageLoader, request: ImageRequest): ImageResult {
		val job = loader.enqueue(request).job
		repeat(500) {
			shadowOf(Looper.getMainLooper()).idle()
			if (job.isCompleted) return@repeat
			Thread.sleep(10)
		}
		return job.getCompleted()
	}

	private fun check(width: Int, height: Int) {
		val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
		val view = ImageView(activity).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
		activity.setContentView(view, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
		shadowOf(Looper.getMainLooper()).idle()

		val photo = Buffer().also {
			Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it.outputStream())
		}
		val loader = ImageLoader.Builder(activity).components {
			add(Fetcher.Factory<Uri> { _, _, _ ->
				Fetcher {
					downloads++
					SourceFetchResult(ImageSource(photo.copy(), FileSystem.SYSTEM), "image/png", DataSource.NETWORK)
				}
			})
		}.build()

		val url = "http://server/photo"
		load(loader, photoPreloadRequest(activity, url)).shouldBeInstanceOf<SuccessResult>().dataSource shouldBe DataSource.NETWORK
		val shown = load(loader, ImageRequest.Builder(activity).data(url).target(view).build())
		shown.shouldBeInstanceOf<SuccessResult>().dataSource shouldBe DataSource.MEMORY_CACHE
		downloads shouldBe 1
	}

	@Test
	fun landscapePhoto() = check(1620, 1080)

	@Test
	fun portraitPhoto() = check(720, 1080)

	@Test
	fun smallPhoto() = check(320, 240)

	@Test
	fun photoLargerThanTheScreen() = check(4000, 3000)
}
