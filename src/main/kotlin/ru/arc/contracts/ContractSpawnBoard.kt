package ru.arc.contracts

import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.scene.PacketDisplayScene
import ru.arc.paper.scene.PaperSpatialControls
import ru.arc.paper.scene.PaperSpatialSpace
import ru.arc.paper.scene.SceneAudience
import ru.arc.paper.scene.SpatialControlController
import ru.arc.paper.scene.SpatialControlFrame
import ru.arc.paper.scene.SpatialSceneKey
import java.util.concurrent.CompletableFuture
import java.util.logging.Level

/** Public examples of demand. Only the player's eventual NPC click can grant submission access. */
internal object ContractSpawnBoard {
    private var tasks: LifecycleTaskScope? = null
    private var displays: PaperPacketDisplays? = null
    private var board: Board? = null
    private var drain = CompletableFuture.completedFuture<Void>(null)

    fun enable(plugin: Plugin) {
        shutdown()
        if (!ContractsManager.submissionsEnabled() || ContractsRuntime.serverName != "spawn" ||
            !plugin.server.pluginManager.isPluginEnabled("packetevents")) return
        val scope = LifecycleTaskScope()
        tasks = scope
        scope.runTimer(1L, 20L) {
            if (!drain.isDone || drain.isCompletedExceptionally) return@runTimer
            try {
                val world = plugin.server.getWorld(ContractOriginGate.ORIGIN_WORLD)
                if (world == null || !ContractsManager.submissionsEnabled() ||
                    !world.players.any(ContractSpawnBoardLayout::nearby)) {
                    board?.clear()
                    return@runTimer
                }
                val current = board ?: run {
                    val owner = PaperPacketDisplays(plugin, "contract-board").also { displays = it }
                    Board(plugin, owner).also { board = it }
                }
                current.refresh(world)
            } catch (failure: Throwable) {
                if (failure !is Exception && failure !is LinkageError) throw failure
                shutdown()
                plugin.logger.log(Level.WARNING, "Contract spawn board stopped until reload", failure)
            }
        }
    }

    fun shutdown(): CompletableFuture<Void> {
        tasks?.close()
        tasks = null
        val previous = board.also { board = null }
        val owner = displays.also { displays = null } ?: return drain.copy()
        // Stop accepting input immediately. The packet owner also drains the native control removals.
        try {
            previous?.close()
        } finally {
            drain = owner.closeAsync()
        }
        return drain.copy()
    }

    private class Board(plugin: Plugin, displays: PaperPacketDisplays) : SpatialControlController<World, Unit>() {
        private val key = SpatialSceneKey("contract-board")
        private val space = PaperSpatialSpace()
        private val audience = SceneAudience.Public(displays.createAudienceGroup(ContractSpawnBoardLayout::nearby))
        private val scene = PacketDisplayScene<String>(displays)
        private val controls = PaperSpatialControls(plugin, displays, this)
        private var shown: SpatialControlFrame<World, Unit>? = null
        private var samples = emptyList<String>()

        fun refresh(world: World) {
            if (shown?.context !== world) clear()
            if (!space.clear(world, ContractSpawnBoardLayout.volume)) return clear()
            val now = System.currentTimeMillis()
            val groups = ContractOriginGate.routes().toSortedMap().values.distinct()
            val next = boardSamples(groups.map { group ->
                ContractsManager.deskOffers(group, now).map { it.itemKey }.filter(PaperContractItems::available)
            })
            if (shown == null || next != samples || !scene.isValid()) {
                scene.apply(ContractSpawnBoardLayout.frame(world, audience, next.mapNotNull(PaperContractItems::preview)))
                samples = next
            }
            if (!controls.contains(key)) {
                val frame = ContractSpawnBoardLayout.controls(world, audience)
                controls.apply(key, frame)
                shown = frame
            }
        }

        override fun current(player: Player, scene: SpatialSceneKey) = shown?.takeIf {
            scene == key && player.world === it.context && ContractsManager.submissionsEnabled()
        }

        override fun activate(player: Player, scene: SpatialSceneKey, context: World, action: Unit) {
            if (current(player, scene)?.context === context) NpcContractsGui.openInventoryOffers(player)
        }

        override fun inputFailed(player: Player, scene: SpatialSceneKey, context: World, failure: Exception) = clear()

        fun clear() {
            if (shown == null) return
            shown = null
            controls.clear(key)
            scene.reset()
        }

        fun close() {
            shown = null
            controls.close()
            scene.close()
        }
    }
}

/** Give each buyer a place before filling spare positions. Avoid showing cod twice for a generic fish order. */
internal fun boardSamples(groups: List<List<String>>): List<String> {
    val selected = linkedSetOf<String>()
    val candidates = groups.map { keys ->
        keys.map { if (it == PaperContractItems.ANY_RAW_FISH) PaperContractItems.rawFishKeys.first() else it }
    }
    for (group in candidates) group.firstOrNull { it !in selected }?.let(selected::add)
    val slots = if (selected.size > 4) ContractSpawnBoardLayout.SLOTS else 4
    for (group in candidates) for (key in group) {
        if (selected.size >= slots) break
        selected.add(key)
    }
    return selected.take(ContractSpawnBoardLayout.SLOTS)
}
