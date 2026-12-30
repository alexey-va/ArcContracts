package ru.arc.contracts

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ContractBuyerRouteMapTest {
    private val spawn = BuyerPoint(.58, 71.0, .59)
    private val board = BuyerPoint(-51.5, 72.0625, -.5)

    @Test
    fun `the arrow turns relative to the viewer and wraps at north`() {
        val south = spawn.copy(z = 4.0)
        buyerArrow(spawn, 0f, south) shouldBe "↑"
        buyerArrow(spawn, -90f, south) shouldBe "→"
        buyerArrow(spawn, 90f, south) shouldBe "←"
        buyerArrow(spawn, 180f, south) shouldBe "↓"
        buyerArrow(spawn, 179f, spawn.copy(x = .6, z = -4.0)) shouldBe "↑"
        buyerArrow(spawn, -540f, spawn.copy(z = -4.0)) shouldBe "↑"
    }

    @Test
    fun `players from spawn and the sign use public ramps and stop in front of counters`() {
        val entrances = mapOf(
            BuyerDesk.ARTHUR to BuyerPoint(-47.5, 71.0, .5),
            BuyerDesk.MATEO to BuyerPoint(-37.5, 72.0, 56.5),
            BuyerDesk.GRIGORY to BuyerPoint(57.5, 72.0, 48.5),
            BuyerDesk.MILA to BuyerPoint(45.5, 69.0, 60.5),
            BuyerDesk.MAKAR to BuyerPoint(-37.5, 70.0, -47.5),
        )
        for (start in listOf(spawn, board)) for ((desk, entrance) in entrances) {
            val path = ContractBuyerRouteMap.path(start, desk)
            if (start == board && desk == BuyerDesk.ARTHUR) {
                (entrance in path.points) shouldBe false
                (path.length < 20.0) shouldBe true
            } else {
                (entrance in path.points) shouldBe true
                if (start == board) {
                    // The workshop branches off the northern stairs after exiting the auction.
                    (BuyerPoint(-47.5, 71.0, .5) in path.points) shouldBe true
                    val stairZ = if (desk == BuyerDesk.MAKAR) -19.5 else 21.5
                    (BuyerPoint(-41.5, 70.0, stairZ) in path.points) shouldBe true
                }
            }
            if (desk == BuyerDesk.MAKAR) {
                (BuyerPoint(-29.5, 67.0, -20.5) in path.points) shouldBe true
                (path.points.last().distance(BuyerPoint(-42.5, 71.0, -60.5)) <= 3.0) shouldBe true
            }
            path.points.last() shouldBe desk.approach
            path.pointAt(path.length + 1.0) shouldBe desk.approach
            (path.length > start.distance(desk.approach)) shouldBe true
        }
    }

    @Test
    fun `the arrow keeps moving up the shallow stairs at the bar instead of returning to the landing`() {
        val feet = BuyerPoint(-31.9, 69.0, 56.5)
        val path = ContractBuyerRouteMap.path(feet, BuyerDesk.MATEO)
        (path.pointAt(1.4).x < feet.x) shouldBe true
    }

    @Test
    fun `walking the guidance converges after every change of buyer including the guild side stairs`() {
        for (start in listOf(spawn, board) + BuyerDesk.entries.map { it.approach }) {
            for (desk in BuyerDesk.entries) {
                var point = start
                var steps = 0
                while (point.distance(desk.approach) > .5 && steps++ < 250) {
                    point = ContractBuyerRouteMap.path(point, desk).pointAt(1.0)
                }
                (point.distance(desk.approach) <= .5) shouldBe true
            }
        }
        val shortcut = ContractBuyerRouteMap.path(BuyerDesk.GRIGORY.approach, BuyerDesk.MILA)
        (BuyerPoint(57.5, 69.0, 53.5) in shortcut.points) shouldBe true
        (shortcut.length < 50.0) shouldBe true
    }
}
