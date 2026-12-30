package ru.arc.contracts

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import net.citizensnpcs.api.CitizensAPI
import net.citizensnpcs.api.npc.NPC
import net.citizensnpcs.api.npc.NPCRegistry
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Location
import org.bukkit.Particle
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.entity.Villager
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.junit.jupiter.api.Test
import ru.arc.core.PaperArcRuntime
import ru.arc.core.Tasks
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class ContractBuyerRoutesTest {
    @Test
    fun `directions are private, replaceable, independent of the hand and never grant submission`() {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("BuyerRoutesTest")
            paper.createSimplePlugin("Citizens")
            PaperArcRuntime.installScheduling(plugin)
            val spawn = mockk<World>()
            every { spawn.name } returns ContractOriginGate.ORIGIN_WORLD
            every { spawn.isChunkLoaded(any<Int>(), any<Int>()) } returns true
            every { spawn.getBlockAt(any<Int>(), any<Int>(), any<Int>()).isPassable } returns true
            val bars = mutableListOf<BossBar>()
            val player = mockk<Player>(relaxUnitFun = true)
            val id = UUID.randomUUID()
            var pos = BuyerPoint(.58, 71.0, .59)
            every { player.uniqueId } returns id
            every { player.server } returns paper.server
            every { player.isOnline } returns true
            every { player.isDead } returns false
            every { player.world } returns spawn
            every { player.x } answers { pos.x }
            every { player.y } answers { pos.y }
            every { player.z } answers { pos.z }
            every { player.yaw } returns -90f
            every { player.location } answers { Location(spawn, pos.x, pos.y, pos.z) }
            every { player.showBossBar(capture(bars)) } returns Unit
            val visitor = paper.addPlayer("Visitor")
            val registry = mockk<NPCRegistry>()
            fun buyer(npcId: Int, entityId: Int, at: BuyerPoint): Villager {
                val actor = mockk<Villager>()
                every { actor.world } returns spawn
                every { actor.isValid } returns true
                every { actor.isInvisible } returns false
                every { actor.entityId } returns entityId
                every { actor.x } returns at.x
                every { actor.y } returns at.y
                every { actor.z } returns at.z
                every { actor.location } answers { Location(spawn, actor.x, actor.y, actor.z) }
                every { player.canSee(actor) } returns true
                every { actor.isTrackedBy(player) } returns true
                every { player.hasLineOfSight(actor) } returns true
                val npc = mockk<NPC> {
                    every { isSpawned } returns true
                    every { entity } returns actor
                }
                every { registry.getById(npcId) } returns npc
                return actor
            }
            val mateo = buyer(439, 17, BuyerPoint(-53.5, 72.0, 57.5))
            val makar = buyer(465, 18, BuyerPoint(-42.5, 71.0, -60.5))
            every { registry.getById(367) } returns null
            val order = ContractDeskOffer("minecraft:apple") { _, _ -> true }
            mockkObject(ContractsManager, NpcContractsGui)
            mockkStatic(ContractsManager::class, CitizensAPI::class)
            try {
                every { CitizensAPI.hasImplementation() } returns true
                every { CitizensAPI.getNPCRegistry() } returns registry
                every { ContractsManager.submissionsEnabled() } returns true
                every { ContractsManager.deskOffers(any(), any(), null) } returns listOf(order)
                every { NpcContractsGui.buyerName(any()) } returns "Матео"
                every { NpcContractsGui.buyerName("furniture_orders") } returns "Макар"
                ContractBuyerRoutes.enable(plugin)
                ContractBuyerRoutes.start(player, "food_orders")
                ContractBuyerRoutes.isActive(player, "food_orders") shouldBe true
                ContractBuyerRoutes.highlights(visitor) shouldBe null
                ContractBuyerRoutes.highlights(player) shouldBe emptyMap()
                val plain = PlainTextComponentSerializer.plainText()
                plain.serialize(bars.single().name()) shouldContain "Матео · Бар · "
                verify(exactly = 6) {
                    player.spawnParticle(Particle.END_ROD, any<Double>(), any<Double>(), any<Double>(), 1, .0, .0, .0, .0)
                }
                pos = BuyerDesk.MATEO.approach
                every { player.isSneaking } returns true
                paper.performTicks(5)
                ContractBuyerRoutes.highlights(player) shouldBe mapOf(17 to mateo)
                plain.serialize(bars.single().name()) shouldContain "Отпустите"
                every { player.isSneaking } returns false
                paper.performTicks(5)
                plain.serialize(bars.single().name()) shouldContain "Сдать продукты"
                ContractOriginGate.canSubmit(player, "food_orders") shouldBe false
                val first = bars.single()
                ContractBuyerRoutes.start(player, "bank_orders")
                verify(exactly = 1) { player.hideBossBar(first) }
                ContractBuyerRoutes.isActive(player, "food_orders") shouldBe false
                ContractBuyerRoutes.isActive(player, "bank_orders") shouldBe false
                ContractBuyerRoutes.highlights(player) shouldBe null

                ContractBuyerRoutes.start(player, "food_orders")
                paper.performTicks(160)
                ContractBuyerRoutes.isActive(player, "food_orders") shouldBe false
                ContractBuyerRoutes.start(player, "food_orders")
                ContractBuyerRoutes.onChangedWorld(PlayerChangedWorldEvent(player, spawn))
                ContractBuyerRoutes.isActive(player, "food_orders") shouldBe false

                pos = BuyerPoint(-51.5, 72.0625, -.5)
                ContractBuyerRoutes.start(player, "furniture_orders")
                plain.serialize(bars.last().name()) shouldContain "Макар · Мебельная мастерская · "
                pos = BuyerDesk.MAKAR.approach
                paper.performTicks(5)
                ContractBuyerRoutes.highlights(player) shouldBe mapOf(18 to makar)
                plain.serialize(bars.last().name()) shouldContain "«Сдать материалы»"
                ContractOriginGate.canSubmit(player, "furniture_orders") shouldBe false
                ContractBuyerRoutes.shutdown()
                ContractBuyerRoutes.highlights(player) shouldBe null
                verify(exactly = 4) { player.hideBossBar(any()) }
                verify(exactly = 0) { player.inventory }
            } finally {
                ContractBuyerRoutes.shutdown()
                unmockkStatic(ContractsManager::class, CitizensAPI::class)
                unmockkObject(ContractsManager, NpcContractsGui)
                Tasks.reset()
            }
        }
    }
}
