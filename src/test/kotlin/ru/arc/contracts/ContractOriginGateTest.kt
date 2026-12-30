package ru.arc.contracts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import net.citizensnpcs.api.CitizensAPI
import net.citizensnpcs.api.npc.NPC
import net.citizensnpcs.api.npc.NPCRegistry
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.entity.Villager
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class ContractOriginGateTest : StringSpec({
    val player = mockk<Player>()
    val origin = mockk<World>()
    val survival = mockk<World>()

    every { player.isOnline } returns true
    every { player.world } returns origin
    every { origin.name } returns "rc_origin_spawn"
    every { survival.name } returns "classic_survival"

    fun npc(number: Int) = mockk<NPC> { every { id } returns number }

    "accepts an unexpired click grant for its player and group" {
        val playerId = UUID.randomUUID()
        ContractOriginGate.isGrantUsable(
            ContractOriginGate.Grant(playerId, npc(390), "guild_orders", 2_000L),
            playerId,
            "guild_orders",
            1_999L,
        ) shouldBe true
    }

    "accepts grants for each canonical public desk group" {
        val playerId = UUID.randomUUID()
        for ((id, group) in ContractsConfig.DEFAULT_SUBMISSION_NPC_ROUTES) {
            val grant = ContractOriginGate.Grant(playerId, npc(id), group, 2_000L)
            ContractOriginGate.isGrantUsable(grant, playerId, grant.group, 1_999L) shouldBe true
        }
    }

    "rejects a grant for another group or player" {
        val playerId = UUID.randomUUID()
        val grant = ContractOriginGate.Grant(playerId, npc(390), "guild_orders", 2_000L)
        ContractOriginGate.isGrantUsable(grant, playerId, "forge_orders", 1_000L) shouldBe false
        ContractOriginGate.isGrantUsable(grant, UUID.randomUUID(), "guild_orders", 1_000L) shouldBe false
    }

    "rejects an expired grant at its deadline" {
        val playerId = UUID.randomUUID()
        ContractOriginGate.isGrantUsable(
            ContractOriginGate.Grant(playerId, npc(390), "guild_orders", 2_000L),
            playerId,
            "guild_orders",
            2_000L,
        ) shouldBe false
    }

    "keeps the legacy location predicate limited to online Origin players" {
        ContractOriginGate.isInOrigin(player) shouldBe true
        every { player.world } returns survival
        ContractOriginGate.isInOrigin(player) shouldBe false
        every { player.world } returns origin
        every { player.isOnline } returns false
        ContractOriginGate.isInOrigin(player) shouldBe false
    }

    "replacing Makar at the same spot requires a click on the new registered NPC" {
        MockBukkitTestRuntime.open().use { paper ->
            paper.createSimplePlugin("Citizens")
            val spawn = paper.addSimpleWorld(ContractOriginGate.ORIGIN_WORLD)
            val anchor = spawn.spawnLocation
            val buyer = paper.addPlayer("Buyer").also { it.teleport(anchor) }
            val actor = mockk<Villager> {
                every { world } returns spawn
                every { location } returns anchor
            }
            val uuid = UUID.randomUUID()
            fun makar() = npc(465).also { desk ->
                every { desk.uniqueId } returns uuid
                every { desk.isSpawned } returns true
                every { desk.entity } returns actor
            }
            val original = makar()
            val replacement = makar()
            var registered = original
            val registry = mockk<NPCRegistry> { every { getById(465) } answers { registered } }
            val group = "furniture_orders"
            mockkStatic(CitizensAPI::class)
            try {
                every { CitizensAPI.getNPCRegistry() } returns registry
                ContractOriginGate.grantFromNpcClick(buyer, original) shouldBe true
                ContractOriginGate.canSubmit(buyer, group) shouldBe true
                registered = replacement
                ContractOriginGate.canSubmit(buyer, group) shouldBe false
                registered = original
                ContractOriginGate.canSubmit(buyer, group) shouldBe false
                registered = replacement
                ContractOriginGate.grantFromNpcClick(buyer, replacement) shouldBe true
                ContractOriginGate.grantFromNpcClick(buyer, original) shouldBe false
                ContractOriginGate.canSubmit(buyer, group) shouldBe false
                ContractOriginGate.grantFromNpcClick(buyer, replacement) shouldBe true
                buyer.teleport(anchor.clone().add(4.5, 0.0, 0.0))
                ContractOriginGate.canSubmit(buyer, group) shouldBe true
                buyer.teleport(anchor.clone().add(4.51, 0.0, 0.0))
                ContractOriginGate.canSubmit(buyer, group) shouldBe false
            } finally {
                ContractOriginGate.revoke(buyer.uniqueId)
                unmockkStatic(CitizensAPI::class)
            }
        }
    }
})
