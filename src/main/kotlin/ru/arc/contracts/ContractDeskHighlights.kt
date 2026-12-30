package ru.arc.contracts

import io.papermc.paper.event.player.PlayerInventorySlotChangeEvent
import io.papermc.paper.event.player.PlayerUntrackEntityEvent
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerItemHeldEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerSwapHandItemsEvent
import org.bukkit.plugin.Plugin
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.ScheduledTask
import ru.arc.origin.api.ArcOriginViewerGlow
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** One main-hand read per viewer per pass, even when several counters are in tracking range. */
internal class DeskViewer(val player: Player) {
    val id: UUID = player.uniqueId
    val key = id.toString()
    private val held = player.inventory.itemInMainHand
    val hand = PaperContractItems.keyOf(held)
    val handIcon get() = PaperContractItems.previewKey(held, hand)
    private var rank: ContractRankPolicy? = null
    fun policy() = rank ?: ContractRankPolicyResolver.resolve(player).also { rank = it }
    private var wanted: MutableMap<Int, LivingEntity>? = null

    fun mark(actor: LivingEntity) {
        (wanted ?: mutableMapOf<Int, LivingEntity>().also { wanted = it })[actor.entityId] = actor
    }

    fun targets(): Map<Int, LivingEntity> = ContractBuyerRoutes.highlights(player) ?: wanted ?: emptyMap()
}

internal fun matchingDesk(offers: List<ContractDeskOffer>, viewer: DeskViewer): Boolean =
    viewer.hand != null && offers.any {
        PaperContractItems.matchesKey(it.itemKey, viewer.hand) && it.accepts(viewer.key, viewer::policy)
    }

/**
 * Never touch the actor's public glowing flag. Track client entity IDs, since Citizens
 * may reuse an NPC UUID across despawn/respawn. Route bulk edits through one next-tick read.
 */
internal class ContractDeskHighlights(
    private val plugin: Plugin,
    private val refresh: (Set<UUID>) -> Unit,
) : Listener {
    private val selected = mutableMapOf<UUID, Map<Int, LivingEntity>>()
    private var glow: ArcOriginViewerGlow? = null
    private var pending = mutableSetOf<UUID>()
    private var scheduled: ScheduledTask? = null
    var scope: LifecycleTaskScope? = null
    val count get() = selected.values.sumOf { it.size }

    fun reconcile(viewers: Map<UUID, DeskViewer>) {
        selected.keys.filterNot { it in viewers }.forEach { id ->
            val viewer = plugin.server.getPlayer(id)
            if (viewer == null) selected.remove(id) else apply(viewer, emptyMap())
        }
        viewers.values.forEach { apply(it.player, it.targets()) }
    }

    fun apply(viewer: Player, wanted: Map<Int, LivingEntity>) {
        val id = viewer.uniqueId
        val current = selected[id].orEmpty()
        if (current.isEmpty() && wanted.isEmpty()) return
        val owner = glow ?: plugin.server.servicesManager.load(ArcOriginViewerGlow::class.java)?.also { glow = it } ?: return
        for ((key, actor) in current) if (wanted[key] !== actor) owner.setEntityGlowingFor(actor, viewer, false, SOURCE)
        for ((key, actor) in wanted) if (current[key] !== actor) owner.setEntityGlowingFor(actor, viewer, true, SOURCE)
        if (wanted.isEmpty()) selected.remove(id) else selected[id] = wanted
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onHeld(event: PlayerItemHeldEvent) = mark(event.player)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSwap(event: PlayerSwapHandItemsEvent) = mark(event.player)

    @EventHandler(priority = EventPriority.MONITOR)
    fun onSlot(event: PlayerInventorySlotChangeEvent) {
        if (event.slot == event.player.inventory.heldItemSlot) mark(event.player)
    }

    @EventHandler
    fun onChangedWorld(event: PlayerChangedWorldEvent) {
        apply(event.player, emptyMap())
        mark(event.player)
    }

    @EventHandler
    fun onUntrack(event: PlayerUntrackEntityEvent) {
        val id = event.player.uniqueId
        val targets = selected[id] ?: return
        val key = event.entity.entityId
        if (key in targets) apply(event.player, targets - key)
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        val id = event.player.uniqueId
        pending.remove(id)
        selected.remove(id) // The shared owner already forgets the disconnected channel.
    }

    fun mark(player: Player) {
        val tasks = scope ?: return
        if (!ContractOriginGate.isInOrigin(player)) return
        pending.add(player.uniqueId)
        if (scheduled != null) return
        scheduled = tasks.runLater(1) {
            scheduled = null
            val changed = pending
            pending = mutableSetOf()
            if (changed.isNotEmpty()) refresh(changed)
        }
    }

    fun stopUpdates() {
        scope = null
        scheduled?.cancel()
        scheduled = null
        pending.clear()
    }

    fun closeAsync(): CompletableFuture<Void> {
        val owner = glow.also { glow = null }
        selected.clear()
        return owner?.clearEntityGlow(SOURCE) ?: CompletableFuture.completedFuture(null)
    }

    private companion object {
        const val SOURCE = "contract-desks"
    }
}
