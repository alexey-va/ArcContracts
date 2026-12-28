package ru.arc.contracts

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.junit.jupiter.api.Test
import ru.arc.paper.display.PacketDisplayAudienceGroup
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.display.PaperVisualAudience
import ru.arc.paper.display.VisualDetail
import java.util.UUID
import kotlin.math.abs

class ContractDeskFacingTest {
    private val carrier = mockk<Player>()
    private val location = Location(null, 0.0, 60.0, 0.0, 13f, 27f)
    private val gates = mutableListOf<(Player) -> Boolean>()
    private val groups = mutableListOf<PacketDisplayAudienceGroup>()
    private val layers = mutableListOf<Pair<Location, PacketTextDisplay>>()
    private val renderer = mockk<PaperPacketDisplays>()
    private val sight = mockk<PaperVisualAudience>()
    private val alice = player(1, 4.0, 0.0)
    private val bob = player(2, -4.0, 0.0)
    private val claire = player(3, 5.0, 0.0)

    private fun player(n: Long, x: Double, z: Double) = mockk<Player>().also {
        every { it.uniqueId } returns UUID(0, n)
        every { it.x } returns x
        every { it.z } returns z
    }

    init {
        every { carrier.location } answers { location.clone() }
        every { carrier.x } returns 0.0
        every { carrier.z } returns 0.0
        every { carrier.y } returns 60.0
        every { carrier.height } returns 1.8
        every { renderer.createAudienceGroup(capture(gates)) } answers {
            mockk<PacketDisplayAudienceGroup>(relaxUnitFun = true).also { groups.add(it) }
        }
        every { renderer.spawnText(any(), any()) } answers {
            mockk<PacketTextDisplay>(relaxUnitFun = true).also { layers.add(firstArg<Location>().clone() to it) }
        }
        every { sight.detail(any(), any(), any()) } returns VisualDetail.HIDDEN
    }

    @Test
    fun `visitors can circle Mila without losing their own greeting or restarting the visit`() {
        val mila = UUID.fromString("9b6b7f2c-65c1-458b-ad81-f77a7852943f")
        val desk = RequestDesk(renderer, carrier, mila, sight)
        desk.facing(alice, alice.x, alice.z) shouldBe null
        every { sight.detail(any(), any(), any()) } returns VisualDetail.FULL
        fun pages() = listOf(alice, bob).groupBy { requireNotNull(desk.facing(it, it.x, it.z)) }
            .mapValues { (_, viewers) -> mapOf(emptyList<String>() to viewers.associate {
                it.uniqueId to if (it === alice) "Привет, Алиса!" else "Привет, Боб!"
            }) }

        desk.reconcile(pages(), 20) shouldBe setOf(alice.uniqueId, bob.uniqueId)
        val audience = gates.single()
        audience(claire) shouldBe false
        val originals = layers.toList()
        originals.size shouldBe 6 // shared frame and tail, two private greetings
        for ((anchor, display) in originals) {
            anchor.pitch shouldBe 0f
            verify(exactly = 1) { display.billboard = Display.Billboard.VERTICAL }
        }
        for ((index, point) in listOf(0.0 to 4.0, -4.0 to 0.0, 0.0 to -4.0, 4.0 to 0.0).withIndex()) {
            every { alice.x } returns point.first
            every { alice.z } returns point.second
            // The packet gate runs between the one-second speech sweeps.
            audience(alice) shouldBe true
            audience(bob) shouldBe true
            desk.reconcile(pages(), 21L + index)
            desk.visit(alice.uniqueId)?.firstSweep shouldBe 20L
            desk.visit(bob.uniqueId)?.firstSweep shouldBe 20L
        }
        desk.visit(alice.uniqueId)?.beat(24) shouldBe 1L
        layers shouldBe originals
        groups.size shouldBe 1
        every { sight.detail(alice, any(), any()) } returns VisualDetail.HIDDEN
        audience(alice) shouldBe false
        audience(bob) shouldBe true
        desk.close()
        audience(bob) shouldBe false
        layers.forEach { (_, display) -> verify(exactly = 1) { display.remove() } }
    }

    @Test
    fun `each visitor locks a heading on first sight and a later arrival starts from its own position`() {
        val arthur = UUID.fromString("c46e56ea-96f7-4770-8f71-c9ed234ba01b")
        val desk = RequestDesk(renderer, carrier, arthur, sight)
        desk.facing(alice, 2.0, -4.0) shouldBe null
        groups.size shouldBe 0
        every { sight.detail(any(), any(), any()) } returns VisualDetail.FULL

        fun pages(vararg players: Player) = players.groupBy { requireNotNull(desk.facing(it, it.x, it.z)) }
            .mapValues { (_, viewers) -> mapOf(emptyList<String>() to viewers.associate { it.uniqueId to "Привет!" }) }
        desk.reconcile(pages(alice, bob, claire), 20) shouldBe setOf(alice.uniqueId, bob.uniqueId, claire.uniqueId)
        groups.size shouldBe 2
        // The visibility probe and each independently facing rim share the same centre above the head.
        verify { sight.detail(alice, match { abs(it.y - 62.64) < .001 }, match { abs(it - .756) < .001 }) }
        for (rim in layers.distinctBy { it.first.yaw }.map { it.second }) {
            verify { rim.transformation = match { abs(it.translation.y + it.scale.y / 8 - .84f) < .001f } }
        }
        layers.map { it.first.yaw }.toSet() shouldBe setOf(-90f, 90f)
        layers.forEach { (at, display) ->
            at.pitch shouldBe 0f
            verify(exactly = 1) { display.billboard = Display.Billboard.FIXED }
        }
        gates.map { it(alice) } shouldBe listOf(true, false)
        gates.map { it(bob) } shouldBe listOf(false, true)
        gates.map { it(claire) } shouldBe listOf(true, false)

        val layerCount = layers.size
        location.yaw = -167f
        every { alice.z } returns 2.0
        desk.reconcile(pages(alice, bob), 23)
        desk.visit(alice.uniqueId)?.firstSweep shouldBe 20L
        desk.visit(alice.uniqueId)?.yaw shouldBe -90f
        desk.visit(claire.uniqueId) shouldBe null
        gates.none { it(claire) } shouldBe true
        layers.size shouldBe layerCount
        groups.size shouldBe 2

        // The player crosses behind the old sheet. It must disappear before a fresh one is admitted.
        every { alice.x } returns 0.0
        desk.facing(alice, alice.x, alice.z) shouldBe null
        gates.none { it(alice) } shouldBe true
        desk.reconcile(pages(bob), 24)
        desk.visit(alice.uniqueId) shouldBe null
        verify(exactly = 1) { groups[0].close() }
        desk.reconcile(pages(bob, alice), 25)
        desk.visit(alice.uniqueId)?.yaw shouldBe 0f
        desk.visit(alice.uniqueId)?.firstSweep shouldBe 25L
        desk.visit(bob.uniqueId)?.firstSweep shouldBe 20L
        desk.close()
        desk.visit(alice.uniqueId) shouldBe null
        groups.forEach { group -> verify(exactly = 1) { group.close() } }
        layers.forEach { (_, display) -> verify(exactly = 1) { display.remove() } }
    }
}
