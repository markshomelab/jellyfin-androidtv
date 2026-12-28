package org.jellyfin.androidtv.ui.navigation

import android.app.Application
import android.os.Looper
import android.view.KeyEvent
import android.view.KeyEvent.KEYCODE_BACK
import android.view.KeyEvent.KEYCODE_DPAD_CENTER
import android.view.KeyEvent.KEYCODE_DPAD_RIGHT
import android.view.View
import android.view.ViewGroup
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import org.jellyfin.androidtv.auth.repository.SessionRepository
import org.jellyfin.androidtv.auth.repository.UserRepository
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.constant.Extras
import org.jellyfin.androidtv.di.androidModule
import org.jellyfin.androidtv.di.appModule
import org.jellyfin.androidtv.di.authModule
import org.jellyfin.androidtv.di.playbackModule
import org.jellyfin.androidtv.di.preferenceModule
import org.jellyfin.androidtv.di.utilsModule
import org.jellyfin.androidtv.ui.browsing.BrowseGridFragment
import org.jellyfin.androidtv.ui.browsing.MainActivity
import org.jellyfin.androidtv.ui.playback.CustomPlaybackOverlayFragment
import org.jellyfin.androidtv.ui.playback.PlaybackControllerContainer
import org.jellyfin.androidtv.ui.playback.PlaybackLauncher
import org.jellyfin.sdk.Jellyfin
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.HttpClientOptions
import org.jellyfin.sdk.api.client.HttpMethod
import org.jellyfin.sdk.api.client.RawResponse
import org.jellyfin.sdk.api.sockets.SocketApi
import org.jellyfin.sdk.model.ClientInfo
import org.jellyfin.sdk.model.DeviceInfo
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.DisplayPreferencesDto
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.ScrollDirection
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.UserDto
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.mp.KoinPlatform
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.UUID

/** Leaves the regular video player with its folder button, using the real screens and a made-up server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w960dp-h540dp-land-xhdpi")
class VideoFolderTests {
	private val library = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.COLLECTION_FOLDER, name = "Library", collectionType = CollectionType.HOMEVIDEOS, isFolder = true, displayPreferencesId = "library")
	private val root = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.AGGREGATE_FOLDER, name = "Root", isFolder = true)
	private val diskFolder = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.FOLDER, name = "Library on disk", isFolder = true, parentId = root.id)
	private val folder = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.FOLDER, name = "Folder", isFolder = true, displayPreferencesId = "folder", parentId = diskFolder.id)
	private val subfolder = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.FOLDER, name = "Subfolder", isFolder = true, displayPreferencesId = "subfolder", parentId = folder.id)
	private val videos = List(20) { video("Video $it", subfolder) }
	private val libraryVideo = video("Video without a folder", diskFolder)
	private var failing = false

	private fun video(name: String, parent: BaseItemDto) =
		BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.VIDEO, mediaType = MediaType.VIDEO, name = name, parentId = parent.id, primaryImageAspectRatio = 1.5)

	private inner class FakeApi : ApiClient() {
		override val baseUrl = "http://localhost"
		override val accessToken = "token"
		override val clientInfo = ClientInfo("test", "1")
		override val deviceInfo = DeviceInfo("test", "test")
		override val httpClientOptions = HttpClientOptions()
		override val webSocket = mockk<SocketApi>(relaxed = true)
		override fun update(baseUrl: String?, accessToken: String?, clientInfo: ClientInfo, deviceInfo: DeviceInfo) = Unit

		override suspend fun request(
			method: HttpMethod,
			pathTemplate: String,
			pathParameters: Map<String, Any?>,
			queryParameters: Map<String, Any?>,
			requestBody: Any?,
		): RawResponse {
			val all = videos + libraryVideo + subfolder + folder + diskFolder + library + root
			val ids = queryParameters["ids"] as? Collection<*>
			val body = when {
				failing -> error("The server is gone")
				pathTemplate.startsWith("/DisplayPreferences") -> Json.encodeToString(
					DisplayPreferencesDto(id = "x", rememberIndexing = false, primaryImageHeight = 0, primaryImageWidth = 0, customPrefs = emptyMap(), scrollDirection = ScrollDirection.HORIZONTAL, showBackdrop = false, rememberSorting = false, sortOrder = SortOrder.ASCENDING, showSidebar = false)
				)
				pathTemplate == "/Items/{itemId}" -> Json.encodeToString(all.first { it.id.toString() == pathParameters["itemId"].toString() })
				pathTemplate == "/Items/{itemId}/Ancestors" -> Json.encodeToString(listOf(library))
				pathTemplate == "/Items" && !ids.isNullOrEmpty() -> all.filter { item -> ids.any { it.toString() == item.id.toString() } }.let {
					Json.encodeToString(BaseItemDtoQueryResult(items = it, totalRecordCount = it.size, startIndex = 0))
				}
				pathTemplate == "/Items" -> Json.encodeToString(BaseItemDtoQueryResult(items = videos, totalRecordCount = videos.size, startIndex = 0))
				else -> error("No answer for $pathTemplate")
			}
			return RawResponse(body.toByteArray(), 200, emptyMap())
		}
	}

	private lateinit var activity: MainActivity
	private val navigation get() = KoinPlatform.getKoin().get<NavigationRepository>()

	@Before
	fun setUp() {
		// The app starts its own when it is created
		stopKoin()
		startKoin {
			androidContext(RuntimeEnvironment.getApplication())
			modules(androidModule, appModule, authModule, playbackModule, preferenceModule, utilsModule, module {
				single<ApiClient> { FakeApi() }
				single<Jellyfin> { mockk(relaxed = true) }
				single<SessionRepository> { mockk(relaxed = true) { every { currentSession } returns MutableStateFlow(mockk(relaxed = true)) } }
				single<UserRepository> { mockk(relaxed = true) { every { currentUser } returns MutableStateFlow(mockk<UserDto>(relaxed = true)) } }
				single<NavigationRepository> { NavigationRepositoryImpl(Destinations.libraryBrowser(library, null)) }
			})
		}
		activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
		idle()
	}

	@After
	fun tearDown() = stopKoin()

	private fun idle() = repeat(20) {
		// Requests run on other threads
		Thread.sleep(10)
		shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
	}

	private fun open(destination: Destination.Fragment) {
		navigation.navigate(destination)
		idle()
	}

	private fun press(vararg keys: Int) = keys.forEach { key ->
		activity.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, key, 0))
		activity.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_UP, key, 0))
		idle()
	}

	private val screen get() = activity.supportFragmentManager.fragments.single { it.view != null }

	private fun play(vararg items: BaseItemDto) {
		KoinPlatform.getKoin().get<PlaybackLauncher>().launch(activity, items.toList())
		idle()
		(screen is CustomPlaybackOverlayFragment) shouldBe true
	}

	private fun findButton(view: View, label: String): View? = when {
		view.contentDescription == label && view.isFocusable -> view
		view is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findButton(view.getChildAt(it), label) }
		else -> null
	}

	private fun pressFolderButton() {
		press(KEYCODE_DPAD_RIGHT)
		val button = requireNotNull(findButton(screen.requireView(), activity.getString(R.string.lbl_open_containing_folder)))
		button.requestFocus() shouldBe true
		press(KEYCODE_DPAD_CENTER)
	}

	/** Check that the player is gone and the grid of [folder] is there and has the focus. */
	private fun shouldShowFolder(folder: BaseItemDto) {
		(screen is BrowseGridFragment) shouldBe true
		Json.decodeFromString<BaseItemDto>(requireNotNull(screen.requireArguments().getString(Extras.Folder))).id shouldBe folder.id
		screen.requireView().hasFocus() shouldBe true
		KoinPlatform.getKoin().get<PlaybackControllerContainer>().playbackController?.hasFragment() shouldBe false
	}

	@Test
	fun `folder of a video in a shuffled queue`() {
		open(Destinations.libraryBrowser(folder, null))
		play(videos[3], videos[1], videos[2])
		pressFolderButton()
		shouldShowFolder(subfolder)

		// Back skips the player and returns to the folder that was shuffled
		press(KEYCODE_BACK)
		shouldShowFolder(folder)
	}

	@Test
	fun `folder that playback was started from`() {
		open(Destinations.libraryBrowser(folder, null))
		open(Destinations.libraryBrowser(subfolder, null))
		play(videos[0])
		pressFolderButton()
		shouldShowFolder(subfolder)

		// It went back instead of opening the folder a second time
		press(KEYCODE_BACK)
		shouldShowFolder(folder)
	}

	@Test
	fun `video without its parent`() {
		open(Destinations.libraryBrowser(folder, null))
		play(videos[0].copy(parentId = null))
		pressFolderButton()
		shouldShowFolder(subfolder)
	}

	@Test
	fun `video at the top of a library`() {
		open(Destinations.libraryBrowser(folder, null))
		play(libraryVideo)
		pressFolderButton()
		shouldShowFolder(library)
	}

	@Test
	fun `player stays open when the folder can't be found`() {
		open(Destinations.libraryBrowser(folder, null))
		play(videos[0])
		failing = true
		pressFolderButton()
		(screen is CustomPlaybackOverlayFragment) shouldBe true

		// Trying again works
		failing = false
		pressFolderButton()
		shouldShowFolder(subfolder)
	}
}
