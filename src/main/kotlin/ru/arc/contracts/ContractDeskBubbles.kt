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
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private const val RANGE = 24.0
private const val SWEEPS_PER_LINE = 3L
private val MILA_UUID = UUID.fromString("9b6b7f2c-65c1-458b-ad81-f77a7852943f")
private val ARTHUR_UUID = UUID.fromString("c46e56ea-96f7-4770-8f71-c9ed234ba01b")
private typealias PendingPages = MutableMap<List<String>, MutableMap<UUID, String>>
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

// Citizens keeps these UUIDs across respawns and renames.
internal fun deskBubbleLayout(npcUuid: UUID) = when (npcUuid) {
    MILA_UUID -> DeskBubbleLayout.TURNING
    ARTHUR_UUID -> DeskBubbleLayout.COMPACT // The alcove narrows above Arthur's name.
    else -> DeskBubbleLayout.STANDARD
}

/** Minecraft yaw points south at zero. Share a sheet only for identical packet angles. */
internal fun deskFacing(dx: Double, dz: Double): Float? {
    if (!dx.isFinite() || !dz.isFinite() || dx * dx + dz * dz < 1e-8) return null
    val degreesPerStep = 360f / 256
    val degrees = Math.toDegrees(atan2(-dx, dz))
    return (degrees / degreesPerStep).roundToInt().toByte() * degreesPerStep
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

    private fun citizen(id: Int) = CitizensAPI.getNPCRegistry().getById(id)

    private fun offers(group: String, now: Long) =
        ContractsManager.deskOffers(group, now).filter { PaperContractItems.available(it.itemKey) }

    fun routeChanged(player: Player) = highlights.mark(player)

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
                    val actor = deskActor(citizen(npcId)) ?: continue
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
            val npc = citizen(id)
            val actor = deskActor(npc)
            if (desks[id]?.carrier !== actor) retire(id)
            if (npc == null || actor == null) continue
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
            var desk = desks[id]
            val cards = linkedMapOf<Float, PendingPages>()
            for (player in trackers) {
                if (!player.isOnline || !player.isValid || player.world !== actor.world || !player.canSee(actor)) continue
                val viewer = viewers.getOrPut(player.uniqueId) { DeskViewer(player) }
                val dx = player.x - actor.x
                val dy = player.y - actor.y
                val dz = player.z - actor.z
                if (dx * dx + dy * dy + dz * dz > RANGE * RANGE) {
                    if (matchingDesk(offers, viewer)) viewer.mark(actor)
                    continue
                }
                val visit = desk?.visit(viewer.id)
                val arrived = visit?.firstSweep ?: sweep
                val card = requestCard(offers, viewer.key, group, viewer.hand, player.name,
                    visit?.beat(sweep) ?: 0L,
                    Math.floorMod(arrived + viewer.id.leastSignificantBits, 7), visit?.itemFirst, viewer::policy) ?: continue
                if (card.matchesHand) viewer.mark(actor)
                if (desk == null) {
                    val owner = displays ?: PaperPacketDisplays(plugin, "contract-desks").also { displays = it }
                    desk = RequestDesk(owner, actor, npc.uniqueId)
                    desks[id] = desk
                }
                val yaw = desk.facing(player, dx, dz) ?: continue
                val item = if (card.matchesHand && card.item != null) viewer.handIcon else card.item
                cards.getOrPut(yaw, ::linkedMapOf).getOrPut(listOfNotNull(item), ::linkedMapOf)[viewer.id] = card.line
            }
            if (desk == null || cards.isEmpty()) {
                retire(id)
                continue
            }
            audience.addAll(desk.reconcile(cards, sweep))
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

/** A visit retains its first speech beat independently of other players and the sheet orientation. */
internal class RequestDesk(
    private val displays: PaperPacketDisplays,
    val carrier: LivingEntity,
    npcUuid: UUID,
    private val sight: PaperVisualAudience = PaperVisualAudience(RANGE, RANGE, RANGE),
) : AutoCloseable {
    class Visit(val firstSweep: Long, val itemFirst: Boolean, val yaw: Float) {
        fun beat(sweep: Long): Long = (sweep - firstSweep) / SWEEPS_PER_LINE
    }

    private val visits = mutableMapOf<UUID, Visit>()
    private val layout = deskBubbleLayout(npcUuid)
    private val center = carrier.location
    private val sheets = mutableMapOf<Float, Sheet>()
    var groups = 0
        private set
    val icons get() = sheets.values.sumOf { it.bubble.icons }

    fun visit(viewer: UUID) = visits[viewer]

    fun facing(player: Player, dx: Double, dz: Double): Float? {
        val visit = visits[player.uniqueId]
        if (visit != null) {
            return visit.yaw.takeIf { sheets.getValue(it).inView(dx, dz) }
        }
        if (!visible(player)) return null
        // A single upright sheet faces every camera independently. Walking around it needs no new packets.
        return if (layout == DeskBubbleLayout.TURNING) 0f else deskFacing(dx, dz)
    }

    fun reconcile(cards: Map<Float, Map<List<String>, Map<UUID, String>>>, sweep: Long): Set<UUID> {
        sheets.keys.filterNot { it in cards }.forEach { sheets.remove(it)?.close() }
        val viewers = mutableSetOf<UUID>()
        groups = 0
        for ((yaw, pages) in cards) {
            val sheet = sheets.getOrPut(yaw) { Sheet(yaw) }
            val accepted = sheet.bubble.setPages(pages, PaperContractItems::preview)
            sheet.viewers = accepted
            if (accepted.isEmpty()) {
                sheets.remove(yaw)?.close()
                continue
            }
            val speechOnly = pages[emptyList()].orEmpty()
            accepted.forEach { id ->
                check(viewers.add(id)) { "A visitor cannot be shown two desk headings" }
                visits.getOrPut(id) { Visit(sweep, id !in speechOnly, yaw) }
            }
            groups += pages.values.count { page -> page.keys.any { it in accepted } }
        }
        visits.keys.retainAll(viewers)
        return viewers
    }

    private fun visible(player: Player): Boolean {
        center.x = carrier.x
        center.y = carrier.y + carrier.height + layout.centreY
        center.z = carrier.z
        return sight.detail(player, center, layout.sightRadius) != VisualDetail.HIDDEN
    }

    private inner class Sheet(heading: Float) : AutoCloseable {
        private val normalX = -sin(Math.toRadians(heading.toDouble()))
        private val normalZ = cos(Math.toRadians(heading.toDouble()))
        var viewers = emptySet<UUID>()
        private val audience = displays.createAudienceGroup { player ->
            player.uniqueId in viewers && inView(player.x - carrier.x, player.z - carrier.z) && visible(player)
        }
        val bubble = ContractRequestBubble(
            displays, carrier.location.apply { yaw = heading; pitch = 0f }, audience, carrier, layout,
        )

        fun inView(dx: Double, dz: Double) =
            layout == DeskBubbleLayout.TURNING || inFront(dx, dz, normalX, normalZ)

        override fun close() {
            viewers = emptySet()
            try {
                bubble.close()
            } finally {
                audience.close()
            }
        }
    }

    override fun close() {
        visits.clear()
        sheets.values.forEach { it.close() }
        sheets.clear()
        groups = 0
    }
}
