package org.jellyfin.androidtv.ui.browsing

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import kotlin.random.Random

class FittedRowPlanTests : FunSpec({
	val shapes = listOf(2f / 3, 3f / 4, 1f, 4f / 3, 3f / 2, 16f / 9, 9f / 16, 4f, 0.2f)

	fun plan(ratios: List<Float>, height: Int = 224) = FittedRowPlan(1728, 18, height, 1280).apply {
		update(0, ratios.size) { ratios[it] }
	}

	fun FittedRowPlan.describe() = (0 until itemCount).map { listOf(rowOf(it), startOf(it), widthOf(it), heightOf(it)) }

	test("Rows never exceed the width and keep pictures in order") {
		for (height in listOf(80, 166, 224, 360, 510)) {
			val random = Random(height)
			val ratios = List(2000) { shapes.random(random) }
			val plan = plan(ratios, height)

			for (position in ratios.indices) {
				val right = plan.startOf(position) + plan.widthOf(position)
				right shouldBeLessThanOrEqual 1728
				plan.widthOf(position) shouldBeLessThanOrEqual 1281
				if (position == 0) continue

				if (plan.rowOf(position) == plan.rowOf(position - 1)) {
					plan.startOf(position) shouldBe plan.startOf(position - 1) + plan.widthOf(position - 1) + 18
				} else {
					plan.rowOf(position) shouldBe plan.rowOf(position - 1) + 1
					plan.startOf(position) shouldBe 0
				}
			}
		}
	}

	test("Full rows reach the right edge at about the wanted height") {
		val random = Random(1)
		val ratios = List(1000) { shapes.take(6).random(random) }
		val plan = plan(ratios)

		for (position in 0 until ratios.lastIndex) {
			if (plan.rowOf(position) == plan.rowOf(position + 1) || plan.rowOf(position) == plan.rowCount - 1) continue
			plan.startOf(position) + plan.widthOf(position) shouldBeInRange 1727..1728
			plan.heightOf(position) shouldBeInRange 165..303
		}
	}

	test("Portrait rows hold more pictures than landscape rows") {
		val plan = plan(List(100) { if (it < 50) 2f / 3 else 3f / 2 })
		val perRow = (0 until 100).groupBy { plan.rowOf(it) }.mapValues { it.value.size }
		perRow.getValue(0) shouldBe 10
		perRow.getValue(plan.rowCount - 2) shouldBe 5
	}

	test("Pictures line up with the grid columns") {
		val random = Random(3)
		val ratios = List(1000) { shapes.random(random) }
		val plan = FittedRowPlan(1728, 16, 224, 1280, step = 4).apply { update(0, ratios.size) { ratios[it] } }

		for (position in ratios.indices) {
			plan.startOf(position) % 4 shouldBe 0
			plan.widthOf(position) % 4 shouldBe 0
			plan.startOf(position) + plan.widthOf(position) shouldBeLessThanOrEqual 1728
			if (position > 0 && plan.rowOf(position) == plan.rowOf(position - 1)) {
				plan.startOf(position) shouldBe plan.startOf(position - 1) + plan.widthOf(position - 1) + 16
			}
		}
	}

	test("An incomplete last row is not stretched") {
		val plan = plan(listOf(1f, 1f))
		plan.heightOf(0) shouldBe 224
		plan.widthOf(1) shouldBe 224
	}

	test("Loading in batches, removing and changing give the same rows as planning at once") {
		val random = Random(2)
		val ratios = MutableList(730) { shapes.random(random) }
		val plan = FittedRowPlan(1728, 18, 224, 1280)
		for (loaded in listOf(0, 1, 100, 101, 200, 500, 730)) plan.update(plan.itemCount, loaded) { ratios[it] }
		plan.describe() shouldBe plan(ratios).describe()

		repeat(200) {
			val position = random.nextInt(ratios.size)
			if (it % 2 == 0) ratios.removeAt(position) else ratios[position] = shapes.random(random)
			plan.update(position, ratios.size) { index -> ratios[index] }
			plan.describe() shouldBe plan(ratios).describe()
		}

		plan.update(0, 0) { error("No items") }
		plan.rowCount shouldBe 0
	}

	test("Finds the closest picture in a row") {
		val plan = plan(List(40) { if (it < 10) 2f / 3 else 3f / 2 })
		plan.findInRow(1, 0) shouldBe 10
		plan.findInRow(1, 1728) shouldBe 14
		plan.findInRow(0, plan.centerOf(4)) shouldBe 4
	}
})
