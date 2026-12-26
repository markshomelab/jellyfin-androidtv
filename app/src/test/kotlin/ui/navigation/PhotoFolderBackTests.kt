package org.jellyfin.androidtv.ui.navigation

import androidx.fragment.app.Fragment
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk

class PhotoFolderBackTests : FunSpec({
	fun screen() = Destination.Fragment(Fragment::class, mockk())

	test("The previous screen is the one that going back returns to") {
		val repository = NavigationRepositoryImpl(screen())
		val library = screen()
		val folder = screen()

		repository.previousDestination shouldBe null
		repository.navigate(library)
		repository.previousDestination shouldBe null
		repository.navigate(folder)
		repository.previousDestination shouldBe library
		repository.goBack()
		repository.previousDestination shouldBe null
	}
})
