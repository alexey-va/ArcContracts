package ru.arc.contracts

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import org.bukkit.entity.Player
import org.junit.jupiter.api.Test
import ru.arc.core.PaperArcRuntime
import ru.arc.core.Tasks
import ru.arc.paper.redis.PaperRedisClient
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.redis.ChannelListener
import java.util.UUID

class ContractBuyerJourneyTest {
    @Test
    fun `only the latest validated Survival hint is consumed once and only after arriving on Spawn`() {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("BuyerJourney")
            PaperArcRuntime.installScheduling(plugin)
            val spawn = paper.addSimpleWorld(ContractOriginGate.ORIGIN_WORLD)
            val player = paper.addPlayer("Buyer")
            val elsewhere = paper.addSimpleWorld("vanilla")
            val redis = mockk<PaperRedisClient>(relaxUnitFun = true)
            val channel = "arc:contracts:route:v1"
            val listeners = mutableListOf<ChannelListener>()
            every { redis.registerChannelUnique(channel, capture(listeners)) } returns Unit
            mockkObject(ContractsRuntime, ContractBuyerRoutes)
            try {
                every { ContractsRuntime.serverName } returns "spawn"
                every { ContractsRuntime.redis } returns redis
                every { ContractBuyerRoutes.start(any(), any()) } returns Unit
                ContractBuyerJourney.enable(plugin)
                val receiver = listeners.single()
                val now = System.currentTimeMillis()
                fun message(group: String, sent: Long = now) =
                    ContractsRuntime.gson.toJson(BuyerDestination(player.uniqueId.toString(), group, sent))
                player.teleport(spawn.spawnLocation)
                receiver.consume(channel, message("forge_orders"), "other")
                receiver.consume(channel, message("forge_orders", now - 60_000), "survival")
                receiver.consume(channel, message("forge_orders", now + 60_000), "survival")
                receiver.consume(channel, message("unknown"), "survival")
                receiver.consume(channel, "{}", "survival")
                paper.performTicks(12)
                verify(exactly = 0) { ContractBuyerRoutes.start(any(), any()) }
                player.teleport(elsewhere.spawnLocation) shouldBe true
                player.world.name shouldBe "vanilla"
                receiver.consume(channel, message("food_orders"), "survival")
                receiver.consume(channel, message("forge_orders", now - 1000), "survival")
                paper.performTicks(12)
                verify(exactly = 0) { ContractBuyerRoutes.start(any(), any()) }
                player.teleport(spawn.spawnLocation)
                paper.performTicks(12)
                receiver.consume(channel, message("food_orders"), "survival")
                paper.performTicks(12)
                verify(exactly = 1) { ContractBuyerRoutes.start(player, "food_orders") }
                verify(exactly = 1) { ContractBuyerRoutes.start(any(), any()) }
                ContractOriginGate.canSubmit(player, "food_orders") shouldBe false
                ContractBuyerJourney.shutdown()
                verify(exactly = 1) { redis.unregisterChannel(channel, receiver) }
                ContractBuyerJourney.enable(plugin)
                receiver.consume(channel, message("forge_orders", now + 1), "survival")
                paper.performTicks(12)
                verify(exactly = 1) { ContractBuyerRoutes.start(any(), any()) }
            } finally {
                ContractBuyerJourney.shutdown()
                unmockkObject(ContractsRuntime, ContractBuyerRoutes)
                Tasks.reset()
            }
        }
    }

    @Test
    fun `Survival requests a normal spawn command and sends only the buyer hint`() {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("RemoteBuyer")
            val redis = mockk<PaperRedisClient>(relaxUnitFun = true)
            val id = UUID.randomUUID()
            val player = mockk<Player>(relaxUnitFun = true)
            every { player.uniqueId } returns id
            every { player.world.name } returns "vanilla"
            every { player.isOnline } returns true
            every { player.isDead } returns false
            mockkObject(ContractsRuntime, ContractBuyerRoutes)
            mockkStatic(ContractsManager::class)
            try {
                every { ContractsRuntime.serverName } returns "survival"
                every { ContractsRuntime.redis } returns redis
                every { ContractsManager.isLeader() } returns false
                ContractBuyerJourney.enable(plugin)
                ContractBuyerJourney.start(player, "missing")
                ContractBuyerJourney.start(player, "guild_orders")
                verify(exactly = 1) { player.chat("/spawn") }
                val published = mutableListOf<String>()
                verify(exactly = 1) { redis.publish("arc:contracts:route:v1", capture(published)) }
                val hint = ContractsRuntime.gson.fromJson(published.single(), BuyerDestination::class.java)
                hint.group shouldBe "guild_orders"
                hint.player shouldBe id.toString()
                hint.fresh(System.currentTimeMillis()) shouldBe true
                verify(exactly = 0) { ContractBuyerRoutes.start(any(), any()) }
            } finally {
                ContractBuyerJourney.shutdown()
                unmockkStatic(ContractsManager::class)
                unmockkObject(ContractsRuntime, ContractBuyerRoutes)
            }
        }
    }
}
