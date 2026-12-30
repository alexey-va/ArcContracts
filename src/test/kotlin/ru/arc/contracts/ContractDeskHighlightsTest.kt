package ru.arc.contracts

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import io.papermc.paper.event.player.PlayerInventorySlotChangeEvent
import io.papermc.paper.event.player.PlayerUntrackEntityEvent
import net.kyori.adventure.text.Component
import org.bukkit.Material
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerItemHeldEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.ServicePriority
import org.junit.jupiter.api.Test
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.ScheduledTask
import ru.arc.origin.api.ArcOriginViewerGlow
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Logger

class ContractDeskHighlightsTest {
    @Test
    fun `desk uses the shared figure owner privately and releases exactly its own source`() {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DeskGlowTest")
            val player = paper.addPlayer("Buyer")
            val other = paper.addPlayer("Other")
            val actor = mockk<LivingEntity>()
            val respawn = mockk<LivingEntity>()
            every { actor.entityId } returns 83
            every { respawn.entityId } returns 92
            val provider = mockk<ArcOriginViewerGlow>(relaxUnitFun = true)
            val drained = CompletableFuture<Void>()
            every { provider.clearEntityGlow("contract-desks") } returns drained
            plugin.server.servicesManager.register(ArcOriginViewerGlow::class.java, provider, plugin, ServicePriority.Normal)
            val highlights = ContractDeskHighlights(plugin) {}
            val watching = DeskViewer(player).also { it.mark(actor) }
            val viewers = mapOf(player.uniqueId to watching, other.uniqueId to DeskViewer(other))
            repeat(2) { highlights.reconcile(viewers) }
            highlights.count shouldBe 1
            verify(exactly = 1) { provider.setEntityGlowingFor(actor, player, true, "contract-desks") }
            verify(exactly = 0) { provider.setEntityGlowingFor(any(), other, any(), any()) }
            highlights.apply(player, mapOf(respawn.entityId to respawn))
            verify(exactly = 1) { provider.setEntityGlowingFor(actor, player, false, "contract-desks") }
            verify(exactly = 1) { provider.setEntityGlowingFor(respawn, player, true, "contract-desks") }
            val untracked = mockk<PlayerUntrackEntityEvent>()
            every { untracked.player } returns player
            every { untracked.entity } returns respawn
            highlights.onUntrack(untracked)
            highlights.count shouldBe 0
            verify(exactly = 1) { provider.setEntityGlowingFor(respawn, player, false, "contract-desks") }
            highlights.apply(player, mapOf(actor.entityId to actor))
            val close = highlights.closeAsync()
            highlights.count shouldBe 0
            close.isDone shouldBe false
            drained.complete(null)
            close.join()
            verify(exactly = 1) { provider.clearEntityGlow("contract-desks") }
        }
    }

    @Test
    fun `a failed restoration cannot abort a pause or lose the real owner's pending cleanup`() {
        val plugin = mockk<Plugin>()
        every { plugin.logger } returns Logger.getAnonymousLogger().apply { useParentHandlers = false }
        val drained = CompletableFuture<Void>()
        mockkConstructor(ContractDeskHighlights::class)
        try {
            every { anyConstructed<ContractDeskHighlights>().reconcile(emptyMap()) } throws
                NoSuchMethodError("incompatible packet provider")
            every { anyConstructed<ContractDeskHighlights>().closeAsync() } returns drained
            val desks = ContractDeskBubbles(plugin)
            desks.pause()
            desks.status shouldBe DeskBubbleStatus("failed")
            val observer = desks.closeAsync()
            observer.isDone shouldBe false
            desks.closeAsync().cancel(false)
            drained.complete(null) shouldBe true
            observer.join()
            verify(exactly = 1) { anyConstructed<ContractDeskHighlights>().closeAsync() }
        } finally {
            unmockkConstructor(ContractDeskHighlights::class)
        }
    }

    @Test
    fun `slot bursts only recheck the selected hand once on the next tick and never after pause`() {
        val viewer = mockk<Player>()
        val uid = UUID(1, 2)
        every { viewer.uniqueId } returns uid
        every { viewer.isOnline } returns true
        every { viewer.world.name } returns ContractOriginGate.ORIGIN_WORLD
        every { viewer.inventory.heldItemSlot } returns 3
        val slot = mockk<PlayerInventorySlotChangeEvent>()
        every { slot.player } returns viewer
        every { slot.slot } returns 4
        val held = mockk<PlayerItemHeldEvent>()
        every { held.player } returns viewer
        val observers = mutableListOf<Set<UUID>>()
        val updates = mutableListOf<() -> Unit>()
        val tasks = mockk<LifecycleTaskScope>()
        val handle = mockk<ScheduledTask>(relaxUnitFun = true)
        every { tasks.runLater(1L, capture(updates)) } returns handle
        val listen = ContractDeskHighlights(mockk()) { observers.add(it) }
        listen.scope = tasks
        repeat(15) { listen.onSlot(slot) }
        updates.size shouldBe 0
        every { slot.slot } returns 3
        repeat(15) { listen.onSlot(slot); listen.onHeld(held) }
        updates.size shouldBe 1
        observers.size shouldBe 0
        updates.single().invoke()
        observers shouldBe listOf(setOf(uid))
        every { viewer.world.name } returns "survival"
        listen.onHeld(held)
        updates.size shouldBe 1
        every { viewer.world.name } returns ContractOriginGate.ORIGIN_WORLD
        listen.onHeld(held)
        updates.size shouldBe 2
        listen.stopUpdates()
        verify(exactly = 1) { handle.cancel() }
        listen.onHeld(held)
        updates.last().invoke()
        observers.size shouldBe 1
        updates.size shouldBe 2
        val inventory = viewer.inventory
        verify(exactly = 0) { inventory.storageContents }
        verify(exactly = 0) { inventory.itemInMainHand }
    }

    @Test
    fun `one item suffices for discovery but renamed stacks and personal caps never light the actor`() {
        MockBukkitTestRuntime.open().use { paper ->
            val owner = paper.addPlayer("Supplier")
            val visitor = paper.addPlayer("Visitor")
            val order = ContractDeskOffer("minecraft:coal") { key, _ -> key == owner.uniqueId.toString() }
            val desk = listOf(order)
            owner.inventory.setItem(1, ItemStack(Material.COAL, 64))
            matchingDesk(desk, DeskViewer(owner)) shouldBe false
            owner.inventory.setItemInMainHand(ItemStack(Material.COAL, 1))
            visitor.inventory.setItemInMainHand(ItemStack(Material.COAL, 1))
            val current = DeskViewer(owner)
            matchingDesk(desk, current) shouldBe true
            current.handIcon shouldBe "minecraft:coal"
            matchingDesk(emptyList(), current) shouldBe false
            matchingDesk(desk, DeskViewer(visitor)) shouldBe false
            val decorated = ItemStack(Material.COAL).apply {
                editMeta { it.customName(Component.text("Подарок")) }
            }
            owner.inventory.setItemInMainHand(decorated)
            matchingDesk(desk, DeskViewer(owner)) shouldBe false
            owner.inventory.getItem(1)?.amount shouldBe 64
            owner.inventory.itemInMainHand shouldBe decorated
        }
    }
}
