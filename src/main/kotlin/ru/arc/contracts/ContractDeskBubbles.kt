package ru.arc.contracts

import net.citizensnpcs.api.CitizensAPI
import net.citizensnpcs.api.npc.NPC
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.entity.Villager
import org.bukkit.event.HandlerList
import org.bukkit.plugin.Plugin
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.ScheduledTask
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.display.PaperVisualAudience
import ru.arc.paper.display.VisualDetail
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Level
import kotlin.math.cos
import kotlin.math.sin

private const val RANGE = 24.0
private const val SWEEPS_PER_LINE = 3L
private val CLOSE_VIEW_COSINE_SQUARED = cos(Math.toRadians(55.0)).let { it * it }

internal data class DeskBubbleStatus(
    val state: String,
    val desks: Int = 0,
    val groups: Int = 0,
    val icons: Int = 0,
    val viewers: Int = 0,
    val outlines: Int = 0,
)

internal fun deskActor(npc: NPC?): LivingEntity? {
    if (npc?.isSpawned != true) return null
    return (npc.entity as? LivingEntity)?.takeIf {
        (it is Player || it is Villager) && it.isValid && !it.isInvisible &&
            it.world.name == ContractOriginGate.ORIGIN_WORLD
    }
}

/** Face the ArcRanks quest arrival side. The actor can turn or face a workstation behind the counter. */
internal fun deskFacing(npcId: Int, fallback: Float): Float = when (npcId) {
    350 -> 60.923325f // Forge reception
    367 -> -90f // Bank opens to the east
    390, 439 -> 90f // Guild and restaurant guests approach from the west
    else -> fallback
}

internal fun inFront(dx: Double, dz: Double, normalX: Double, normalZ: Double): Boolean {
    val forward = dx * normalX + dz * normalZ
    // At arm's length an oblique bottom corner can overlap the NPC's name.
    val squared = dx * dx + dz * dz
    // At greater distances stop at 60 degrees, before the letters become a thin edge.
    val minCosSquared = if (squared < 3.25 * 3.25) CLOSE_VIEW_COSINE_SQUARED else .25
    return forward > 0.0 && forward * forward >= squared * minCosSquared
}

/** The one-second sweep handles arrivals, demand changes, rotation and despawn. */
internal class ContractDeskBubbles(private val plugin: Plugin) {
    private val desks = mutableMapOf<Int, RequestDesk>()
    private var displays: PaperPacketDisplays? = null
    private var task: ScheduledTask? = null
    private var speechSweep = 0L
    private var retirement: CompletableFuture<Void>? = null
    private val highlights = ContractDeskHighlights(plugin) { ids -> guard { refreshHands(ids) } }
    var status = DeskBubbleStatus("inactive")
        private set

    fun start(tasks: LifecycleTaskScope) {
        if (!ContractsManager.submissionsEnabled()) return
        retirement?.let {
            if (!it.isDone || it.isCompletedExceptionally) {
                status = DeskBubbleStatus(if (it.isDone) "failed" else "draining")
                return
            }
            retirement = null
        }
        val missing = missingProvider()
        if (missing != null) {
            status = DeskBubbleStatus(missing)
            return
        }
        guard {
            status = DeskBubbleStatus("waiting")
            highlights.scope = tasks
            plugin.server.pluginManager.registerEvents(highlights, plugin)
            task = tasks.runTimer(1L, 20L) { guard { refresh() } }
        }
    }

    private inline fun guard(action: () -> Unit) {
        try {
            action()
        } catch (failure: Throwable) {
            if (failure !is Exception && failure !is LinkageError) throw failure
            // A missing model or packet dependency must never block the authoritative click path.
            // A packet owner can have accepted a selection before its caller observes an error.
            // Retire that actual owner, not just the successfully recorded selections.
            closeAsync().whenComplete { _, cleanup ->
                if (cleanup != null) plugin.logger.log(Level.WARNING, "Contract desk visual cleanup failed", cleanup)
            }
            status = DeskBubbleStatus("failed")
            plugin.logger.log(Level.WARNING, "Contract desk visuals stopped until the next reload", failure)
        }
    }

    private fun missingProvider(): String? = when {
        !plugin.server.pluginManager.isPluginEnabled("Citizens") -> "no_citizens"
        !plugin.server.pluginManager.isPluginEnabled("packetevents") -> "no_packets"
        else -> null
    }

    private fun actor(id: Int) = deskActor(CitizensAPI.getNPCRegistry().getById(id))

    private fun offers(group: String, now: Long) =
        ContractsManager.deskOffers(group, now).filter { PaperContractItems.available(it.itemKey) }

    /** Recheck a changed hand on the next tick. Do not iterate over other players or whole inventories. */
    private fun refreshHands(ids: Set<UUID>) {
        if (!ContractsManager.submissionsEnabled() || missingProvider() != null || !CitizensAPI.hasImplementation()) {
            highlights.reconcile(emptyMap())
            return
        }
        val now = System.currentTimeMillis()
        val matching = mutableMapOf<Pair<String, String>, List<ContractDeskOffer>>()
        for (id in ids) {
            val player = plugin.server.getPlayer(id) ?: continue
            if (!ContractOriginGate.isInOrigin(player)) continue
            val viewer = DeskViewer(player)
            if (viewer.hand != null) {
                for ((npcId, group) in ContractOriginGate.routes()) {
                    val actor = actor(npcId) ?: continue
                    if (!actor.isTrackedBy(player) || !player.canSee(actor)) continue
                    val offers = matching.getOrPut(group to viewer.hand) {
                        ContractsManager.deskOffers(group, now, viewer.hand)
                            .filter { PaperContractItems.available(it.itemKey) }
                    }
                    if (matchingDesk(offers, viewer)) viewer.mark(actor)
                }
            }
            highlights.apply(player, viewer.targets())
        }
    }

    private fun refresh() {
        val missing = missingProvider()
        if (!ContractsManager.submissionsEnabled() || missing != null) {
            pause()
            status = DeskBubbleStatus(missing ?: "inactive")
            return
        }
        if (plugin.server.onlinePlayers.isEmpty() || !CitizensAPI.hasImplementation()) {
            clear()
            highlights.reconcile(emptyMap())
            status = DeskBubbleStatus("waiting")
            return
        }
        val now = System.currentTimeMillis()
        // Offers expire on wall time. Speech advances on the existing 20-tick timer so a
        // slightly early callback cannot stretch one line to four seconds and cut the next to two.
        val sweep = speechSweep++
        val viewers = hashMapOf<UUID, DeskViewer>()
        val routes = ContractOriginGate.routes()
        desks.keys.filterNot { it in routes }.forEach(::retire)
        val audience = hashSetOf<UUID>()
        for ((id, group) in routes) {
            val actor = actor(id)
            if (desks[id]?.carrier !== actor) retire(id)
            if (actor == null) continue
            val trackers = actor.trackedBy
            if (trackers.isEmpty()) {
                retire(id)
                continue
            }
            val offers = offers(group, now)
            if (offers.isEmpty()) {
                retire(id)
                continue
            }
            val desk = desks[id]
            val yaw = desk?.yaw ?: deskFacing(id, actor.yaw)
            val angle = Math.toRadians(yaw.toDouble())
            val normalX = -sin(angle)
            val normalZ = cos(angle)
            val cards = linkedMapOf<List<String>, MutableMap<UUID, String>>()
            for (player in trackers) {
                if (!player.isOnline || !player.isValid || player.world !== actor.world || !player.canSee(actor)) continue
                val viewer = viewers.getOrPut(player.uniqueId) { DeskViewer(player) }
                val dx = player.x - actor.x
                val dy = player.y - actor.y
                val dz = player.z - actor.z
                if (dx * dx + dy * dy + dz * dz > RANGE * RANGE || !inFront(dx, dz, normalX, normalZ)) {
                    if (matchingDesk(offers, viewer)) viewer.mark(actor)
                    continue
                }
                val visit = desk?.visit(viewer.id)
                val arrived = visit?.firstSweep ?: sweep
                val card = requestCard(offers, viewer.key, group, viewer.hand, player.name,
                    visit?.beat(sweep) ?: 0L,
                    Math.floorMod(arrived + viewer.id.leastSignificantBits, 7), visit?.itemFirst, viewer::policy) ?: continue
                if (card.matchesHand) viewer.mark(actor)
                val item = if (card.matchesHand && card.item != null) viewer.handIcon else card.item
                cards.getOrPut(listOfNotNull(item), ::linkedMapOf)[viewer.id] = card.line
            }
            if (cards.isEmpty()) {
                retire(id)
                continue
            }
            // A player behind the counter can see the outline without creating any display owners.
            val active = desks.getOrPut(id) {
                val owner = displays ?: PaperPacketDisplays(plugin, "contract-desks").also { displays = it }
                RequestDesk(owner, actor, yaw)
            }
            audience.addAll(active.reconcile(cards, sweep))
        }
        highlights.reconcile(viewers)
        status = DeskBubbleStatus("ready", desks.size, desks.values.sumOf { it.groups },
            desks.values.sumOf { it.icons }, audience.size, highlights.count)
    }

    private fun retire(id: Int) = desks.remove(id)?.close()

    private fun clear() {
        desks.values.forEach { it.close() }
        desks.clear()
    }

    private fun stopUpdates() {
        task?.cancel()
        task = null
        if (highlights.scope != null) HandlerList.unregisterAll(highlights)
        highlights.stopUpdates()
    }

    /** A failed visual cleanup must never interrupt storage recovery or leave admission suspended. */
    fun pause() = guard {
        stopUpdates()
        highlights.reconcile(emptyMap())
        clear()
        status = DeskBubbleStatus("inactive")
    }

    fun closeAsync(): CompletableFuture<Void> {
        retirement?.let { return it.copy() }
        fun attempt(action: () -> CompletableFuture<Void>): CompletableFuture<Void> =
            try { action() } catch (failure: Throwable) { CompletableFuture.failedFuture(failure) }
        val paused = attempt {
            stopUpdates()
            clear()
            CompletableFuture.completedFuture(null)
        }
        val owner = displays.also { displays = null }
        // Core owns the native cursor during disable. Never restore all flags synchronously here.
        val drained = CompletableFuture.allOf(paused, attempt { highlights.closeAsync() },
            attempt { owner?.closeAsync() ?: CompletableFuture.completedFuture(null) })
        retirement = drained
        return drained.copy()
    }
}

/** One fixed sheet per NPC. The display owner handles each viewer's text and matching icon. */
internal class RequestDesk(
    private val displays: PaperPacketDisplays,
    val carrier: LivingEntity,
    val yaw: Float,
) : AutoCloseable {
    class Visit(val firstSweep: Long, val itemFirst: Boolean) {
        fun beat(sweep: Long): Long = (sweep - firstSweep) / SWEEPS_PER_LINE
    }

    private val visits = mutableMapOf<UUID, Visit>()
    private val sight = PaperVisualAudience(RANGE, RANGE, RANGE)
    private val anchor = carrier.location.apply { this.yaw = this@RequestDesk.yaw; pitch = 0f }
    private val normalX = -sin(Math.toRadians(yaw.toDouble()))
    private val normalZ = cos(Math.toRadians(yaw.toDouble()))
    private var viewers = emptySet<UUID>()
    private val audience = displays.createAudienceGroup { it.uniqueId in viewers && visible(it) }
    private val bubble = ContractRequestBubble(displays, anchor, audience, carrier)
    var groups = 0
        private set
    val icons get() = bubble.icons

    fun visit(viewer: UUID) = visits[viewer]

    fun reconcile(pages: Map<List<String>, Map<UUID, String>>, sweep: Long): Set<UUID> {
        viewers = bubble.setPages(pages, PaperContractItems::preview)
        visits.keys.retainAll(viewers)
        val speechOnly = pages[emptyList()].orEmpty()
        viewers.forEach { id -> visits.getOrPut(id) { Visit(sweep, id !in speechOnly) } }
        groups = pages.values.count { page -> page.keys.any { it in viewers } }
        return viewers
    }

    private fun visible(player: Player): Boolean {
        // Hide the reverse side of a fixed sign. Core also enforces tracking and sent chunks.
        if (!inFront(player.x - carrier.x, player.z - carrier.z, normalX, normalZ)) return false
        anchor.x = carrier.x
        anchor.y = carrier.y + carrier.height + ContractRequestBubble.HEAD_GAP + ContractRequestBubble.CENTRE_Y
        anchor.z = carrier.z
        return sight.detail(player, anchor, 1.8) != VisualDetail.HIDDEN
    }

    override fun close() {
        viewers = emptySet()
        visits.clear()
        try {
            bubble.close()
        } finally {
            audience.close()
        }
    }
}
