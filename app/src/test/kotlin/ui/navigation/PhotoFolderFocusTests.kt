package org.jellyfin.androidtv.ui.navigation

import android.app.Application
import android.os.Looper
import android.view.KeyEvent
import android.view.KeyEvent.KEYCODE_BACK
import android.view.KeyEvent.KEYCODE_DPAD_CENTER
import android.view.KeyEvent.KEYCODE_DPAD_DOWN
import android.view.KeyEvent.KEYCODE_DPAD_RIGHT
import android.view.KeyEvent.KEYCODE_ENTER
import android.view.KeyEvent.KEYCODE_F
import android.view.View
import android.view.ViewGroup
import androidx.leanback.widget.BaseGridView
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import org.jellyfin.androidtv.auth.repository.SessionRepository
import org.jellyfin.androidtv.auth.repository.UserRepository
import org.jellyfin.androidtv.di.androidModule
import org.jellyfin.androidtv.di.appModule
import org.jellyfin.androidtv.di.authModule
import org.jellyfin.androidtv.di.playbackModule
import org.jellyfin.androidtv.di.preferenceModule
import org.jellyfin.androidtv.di.utilsModule
import org.jellyfin.androidtv.ui.browsing.BrowseGridFragment
import org.jellyfin.androidtv.ui.browsing.MainActivity
import org.jellyfin.androidtv.ui.search.FolderSearchEntry
import org.jellyfin.androidtv.ui.search.SearchRepository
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

/** Walks through the real screens with a remote and a made-up server, and checks that the folder grid can be used. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w960dp-h540dp-land-xhdpi")
class PhotoFolderFocusTests {
	private val library = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.COLLECTION_FOLDER, name = "Library", collectionType = CollectionType.HOMEVIDEOS, isFolder = true, displayPreferencesId = "library")
	private val folder = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.FOLDER, name = "Folder", isFolder = true, displayPreferencesId = "folder", parentId = library.id)
	private val photos = List(40) {
		BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.PHOTO, mediaType = MediaType.PHOTO, name = "Photo $it", parentId = folder.id, primaryImageAspectRatio = 1.5)
	}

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
			val all = photos + folder + library
			val body = when {
				pathTemplate.startsWith("/DisplayPreferences") -> Json.encodeToString(
					DisplayPreferencesDto(id = "x", rememberIndexing = false, primaryImageHeight = 0, primaryImageWidth = 0, customPrefs = emptyMap(), scrollDirection = ScrollDirection.HORIZONTAL, showBackdrop = false, rememberSorting = false, sortOrder = SortOrder.ASCENDING, showSidebar = false)
				)
				pathTemplate == "/Items/{itemId}" -> Json.encodeToString(all.first { it.id.toString() == pathParameters["itemId"].toString() })
				pathTemplate == "/Items" -> Json.encodeToString(BaseItemDtoQueryResult(items = photos, totalRecordCount = photos.size, startIndex = 0))
				else -> error("No answer for $pathTemplate")
			}
			return RawResponse(body.toByteArray(), 200, emptyMap())
		}
	}

	private val fakeSearch = object : SearchRepository {
		override suspend fun search(searchTerm: String, itemTypes: Collection<BaseItemKind>) = find(itemTypes)
		override suspend fun searchLibrary(libraryId: UUID, searchTerm: String, itemTypes: Collection<BaseItemKind>, limit: Int) = find(itemTypes)
		override suspend fun listFolder(folderId: UUID, separately: Boolean) = emptyList<FolderSearchEntry>()
		override suspend fun getItems(ids: List<UUID>, itemTypes: Collection<BaseItemKind>) = find(itemTypes)
		private fun find(itemTypes: Collection<BaseItemKind>) = Result.success(
			when {
				BaseItemKind.PHOTO in itemTypes -> photos.take(5)
				BaseItemKind.FOLDER in itemTypes -> listOf(folder)
				else -> emptyList()
			}
		)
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
				single<SearchRepository> { fakeSearch }
				single<SessionRepository> { mockk(relaxed = true) { every { currentSession } returns MutableStateFlow(mockk(relaxed = true)) } }
				single<UserRepository> { mockk(relaxed = true) { every { currentUser } returns MutableStateFlow(mockk<UserDto>(relaxed = true)) } }
				single<NavigationRepository> { NavigationRepositoryImpl(Destinations.libraryBrowser(library, null)) }
			})
		}
		// The window has no focus here, the slideshow then always shows its controls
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

	/** From the play button past the next button to the folder button. */
	private fun pressFolderButton() = press(KEYCODE_DPAD_CENTER, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)

	private fun findGrid(view: View): BaseGridView? = when (view) {
		is BaseGridView -> view
		is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findGrid(view.getChildAt(it)) }
		else -> null
	}

	/** Check that the grid on screen reacts to the remote. */
	private fun shouldMoveInGrid() {
		val fragment = activity.supportFragmentManager.fragments.single { it.view != null }
		(fragment is BrowseGridFragment) shouldBe true
		val grid = requireNotNull(findGrid(fragment.requireView()))
		val position = grid.selectedPosition

		press(KEYCODE_DPAD_RIGHT)
		grid.hasFocus() shouldBe true
		grid.selectedPosition shouldBe position + 1
	}

	@Test
	fun `folder of a photo found by searching`() {
		open(Destinations.search("photo"))
		press(KEYCODE_DPAD_DOWN, KEYCODE_DPAD_CENTER)
		pressFolderButton()
		shouldMoveInGrid()
	}

	@Test
	fun `folder of a photo opened from a grid`() {
		open(Destinations.libraryBrowser(library, null))
		press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
		pressFolderButton()
		shouldMoveInGrid()

		// The slideshow has to work again after going back
		press(KEYCODE_BACK)
		pressFolderButton()
		shouldMoveInGrid()
	}

	@Test
	fun `folder of a photo in a running slideshow`() {
		open(Destinations.photoPlayer(photos.first().id, true, null, null))
		pressFolderButton()
		shouldMoveInGrid()
	}

	@Test
	fun `back to the grid from a photo`() {
		open(Destinations.libraryBrowser(library, null))
		press(KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_CENTER)
		navigation.goBack()
		idle()
		shouldMoveInGrid()
	}

	@Test
	fun `folder found by searching`() {
		open(Destinations.folderSearch(library))
		press(KEYCODE_F, KEYCODE_ENTER, KEYCODE_DPAD_CENTER)
		shouldMoveInGrid()
	}

	@Test
	fun `folder opened from another folder`() {
		open(Destinations.libraryBrowser(folder, null))
		open(Destinations.libraryBrowser(library, null))
		shouldMoveInGrid()
	}
}
