package ru.arc.contracts

import net.citizensnpcs.api.CitizensAPI
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.Style
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Particle
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.Plugin
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.ScheduledTask
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlin.math.ceil
import kotlin.math.floor

private fun controlGlyph(glyph: Char): Component = Component.text(glyph, NamedTextColor.WHITE)
    .font(Style.DEFAULT_FONT).decoration(TextDecoration.ITALIC, false).decoration(TextDecoration.BOLD, false)

internal val contractRightClickGlyph = controlGlyph('\uE53C')
internal val contractRightClick: Component = Component.translatable("arc.ui.control.rmb", "ПКМ", contractRightClickGlyph)
internal val contractLeftClick: Component = Component.translatable("arc.ui.control.lmb", "ЛКМ", controlGlyph('\uE53B'))
private val SHIFT = Component.translatable("arc.ui.control.shift", "Shift", controlGlyph('\uE53D'))

private val GOLD = TextColor.color(0xF4D87A)
private val MINT = TextColor.color(0x85DFC4)
private val LIGHT = TextColor.color(0xE8DFD2)
private val UNAVAILABLE = Component.text("Покупатель сейчас недоступен", GOLD)
private val NO_ORDERS = Component.text("У покупателя нет доступных заказов", GOLD)
private const val PULSE_TICKS = 5L
private const val MAX_PULSES = 3 * 60 * 4
private const val ARRIVAL_PULSES = 8 * 4

/** Main-thread, one temporary destination per player. Never creates or extends a submission grant. */
internal object ContractBuyerRoutes : Listener {
    private class Route(val player: Player, val desk: BuyerDesk, val npcId: Int, val name: String) {
        val bar = BossBar.bossBar(Component.empty(), 1f, BossBar.Color.WHITE, BossBar.Overlay.PROGRESS)
        var actor: LivingEntity? = null
        var path: BuyerPath? = null
        var pulses = 0
        var arrived = 0
        var shown = false
        var lastDirection = ""
        var lastDistance = -1
        var lastSneaking = false
    }

    private val active = mutableMapOf<UUID, Route>()
    private var plugin: Plugin? = null
    private var tasks: LifecycleTaskScope? = null
    private var timer: ScheduledTask? = null
    private var warned = false

    fun enable(plugin: Plugin) {
        shutdown()
        this.plugin = plugin
        tasks = LifecycleTaskScope()
        plugin.server.pluginManager.registerEvents(this, plugin)
    }

    fun shutdown() {
        if (plugin == null) return
        HandlerList.unregisterAll(this)
        tasks?.close()
        tasks = null
        timer = null
        active.values.toList().forEach { stop(it.player) }
        plugin = null
        warned = false
    }

    fun isActive(player: Player, group: String): Boolean = active[player.uniqueId]?.desk?.group == group

    fun start(player: Player, group: String) {
        stop(player)
        if (!player.isOnline || player.isDead) return
        if (!ContractOriginGate.isInOrigin(player)) {
            player.sendActionBar(Component.text("Перейдите на спавн через /spawn", GOLD))
            return
        }
        val scope = tasks
        val desk = BuyerDesk.entries.firstOrNull { it.group == group }
        val npcId = ContractOriginGate.routes().entries.firstOrNull { it.value == group }?.key
        if (scope == null || desk == null || npcId == null || !ContractsManager.submissionsEnabled()) {
            player.sendActionBar(UNAVAILABLE)
            return
        }
        val route = Route(player, desk, npcId, NpcContractsGui.buyerName(group))
        active[player.uniqueId] = route
        update(route, mutableMapOf())
        if (!route.shown) return
        changed(player)
        if (timer == null) timer = scope.runTimer(PULSE_TICKS, PULSE_TICKS) {
            val offers = mutableMapOf<BuyerDesk, List<ContractDeskOffer>>()
            for (current in active.values.toList()) update(current, offers)
        }
    }

    fun stop(player: Player) {
        val route = active.remove(player.uniqueId) ?: return
        if (active.isEmpty()) {
            timer?.cancel()
            timer = null
        }
        if (route.shown) player.hideBossBar(route.bar)
        changed(player)
    }

    private fun changed(player: Player) {
        (plugin as? ArcContractsPlugin)?.deskBubbles?.routeChanged(player)
    }

    /** Null preserves ordinary hand matching. An active route suppresses unrelated hand highlights. */
    fun highlights(player: Player): Map<Int, LivingEntity>? {
        val route = active[player.uniqueId] ?: return null
        val actor = route.actor ?: return emptyMap()
        if (!actor.isValid || actor.world !== player.world || actor.isInvisible ||
            actor.location.distanceSquared(player.location) > 24.0 * 24.0 ||
            !actor.isTrackedBy(player) || !player.canSee(actor)
        ) return emptyMap()
        return mapOf(actor.entityId to actor)
    }

    @EventHandler
    fun onChangedWorld(event: PlayerChangedWorldEvent) = stop(event.player)

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) = stop(event.player)

    @EventHandler
    fun onDeath(event: PlayerDeathEvent) = stop(event.entity)

    private fun update(route: Route, offers: MutableMap<BuyerDesk, List<ContractDeskOffer>>) {
        val player = route.player
        if (active[player.uniqueId] !== route) return
        try {
            if (!ContractOriginGate.isInOrigin(player) || player.isDead || route.pulses >= MAX_PULSES) {
                stop(player)
                return
            }
            refresh(route, offers)?.let { reason ->
                stop(player)
                player.sendActionBar(reason)
            }
        } catch (failure: Throwable) {
            if (failure is CancellationException || failure is InterruptedException ||
                failure !is Exception && failure !is LinkageError
            ) throw failure
            // A disappearing optional provider must not cancel the next player's route or the timer.
            stop(player)
            if (!warned) {
                warned = true
                plugin?.logger?.warning("Buyer directions unavailable: ${failure.javaClass.simpleName}")
            }
            player.sendActionBar(UNAVAILABLE)
        }
    }

    private fun refresh(route: Route, offers: MutableMap<BuyerDesk, List<ContractDeskOffer>>): Component? {
        val player = route.player
        val desk = route.desk
        if (route.pulses % 4 == 0) {
            if (ContractOriginGate.groupForNpc(route.npcId) != desk.group ||
                !player.server.pluginManager.isPluginEnabled("Citizens") || !CitizensAPI.hasImplementation()
            ) return UNAVAILABLE
            val available = offers.getOrPut(desk) {
                ContractsManager.deskOffers(desk.group, System.currentTimeMillis())
                    .filter { PaperContractItems.available(it.itemKey) }
            }
            val key = player.uniqueId.toString()
            if (available.none { it.accepts(key) { ContractRankPolicyResolver.resolve(player) } }) return NO_ORDERS
            val npc = CitizensAPI.getNPCRegistry().getById(route.npcId) ?: return UNAVAILABLE
            val actor = deskActor(npc)
            if (actor == null) {
                // Citizens may have unloaded a distant counter. Never force-load it or present
                // a click prompt until a real visible actor is being tracked by this player.
                val stored = npc.storedLocation ?: return UNAVAILABLE
                if (npc.isSpawned || stored.world !== player.world ||
                    player.world.isChunkLoaded(stored.blockX shr 4, stored.blockZ shr 4)
                ) return UNAVAILABLE
            } else if (actor.world !== player.world || !player.canSee(actor)) return UNAVAILABLE
            route.actor = actor
        }
        route.pulses++
        val from = BuyerPoint(player.x, player.y, player.z)
        val actor = route.actor?.takeIf { it.isValid && it.world === player.world && !it.isInvisible }
        val target = actor?.let { BuyerPoint(it.x, it.y, it.z) } ?: desk.approach
        val distance = from.distance(target)
        val reachable = actor != null && distance <= 3.0 && actor.isTrackedBy(player) &&
            player.canSee(actor) && player.hasLineOfSight(actor)
        if (reachable) {
            // A sneaking click at Mateo starts work instead of opening the order menu.
            val standUp = desk == BuyerDesk.MATEO && player.isSneaking
            route.arrived = if (standUp) 0 else route.arrived + 1
            if (route.arrived > ARRIVAL_PULSES) {
                stop(player)
                return null
            }
            render(route, buyerArrow(from, player.yaw, target), 0, standUp)
        } else {
            route.arrived = 0
            val path = route.path?.takeIf { it.points.first() == from }
                ?: ContractBuyerRouteMap.path(from, desk).also { route.path = it }
            // A longer look-ahead cuts the corner by the shelves inside the guild.
            val aim = if (path.length < .6) target else path.pointAt(1.4)
            val metres = ceil(path.length + desk.approach.distance(target)).toInt().coerceAtLeast(1)
            render(route, buyerArrow(from, player.yaw, aim), metres)
            trail(player, path)
        }
        return null
    }

    private fun render(route: Route, arrow: String, metres: Int, standUp: Boolean = false) {
        if (arrow == route.lastDirection && metres == route.lastDistance && standUp == route.lastSneaking) return
        val title = Component.text("$arrow  ", MINT).append(Component.text(route.name, GOLD))
        val label = when {
            standUp -> title.append(Component.text("  Отпустите ", LIGHT)).append(SHIFT)
            metres == 0 -> title.append(Component.text("  ")).append(contractRightClick)
                .append(Component.text("  ${route.desk.action}", LIGHT))
            else -> title.append(Component.text(" · ${route.desk.place} · $metres м", LIGHT))
        }
        route.bar.name(label)
        if (!route.shown) {
            route.player.showBossBar(route.bar)
            route.shown = true
        }
        route.lastDirection = arrow
        route.lastDistance = metres
        route.lastSneaking = standUp
    }

    /** At most 24 private points per second, all close to the viewer. */
    private fun trail(player: Player, path: BuyerPath) {
        val world = player.world
        for (i in 1..6) {
            val distance = i * .65
            if (distance > path.length) return
            val p = path.pointAt(distance)
            val x = floor(p.x).toInt()
            val z = floor(p.z).toInt()
            if (!world.isChunkLoaded(x shr 4, z shr 4)) return
            var y = p.y + .32
            val block = world.getBlockAt(x, floor(y).toInt(), z)
            if (!block.isPassable) {
                val top = block.boundingBox.maxY
                if (top > p.y + .85) return
                y = maxOf(y, top + .2)
            }
            player.spawnParticle(Particle.END_ROD, p.x, y, p.z, 1, .0, .0, .0, .0)
        }
    }
}
