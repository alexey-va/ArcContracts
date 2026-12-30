package ru.arc.contracts

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.plugin.Plugin
import ru.arc.core.LifecycleTaskScope
import ru.arc.redis.network.RedisReplayPolicy
import ru.arc.redis.network.ValidatedRedisTopic
import ru.arc.redis.safety.BoundedJsonCodec
import ru.arc.redis.safety.JsonObjectContract
import ru.arc.redis.safety.JsonResourceBounds
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** A short-lived direction hint only. The destination still requires its own live Citizens click. */
internal data class BuyerDestination(val player: String, val group: String, val sent: Long) {
    fun validate() {
        require(UUID.fromString(player).toString() == player && BuyerDesk.entries.any { it.group == group } && sent > 0)
    }
    fun fresh(now: Long) = sent in (now - 45_000)..(now + 5_000)
}

internal object ContractBuyerJourney : Listener {
    private var topic: ValidatedRedisTopic<BuyerDestination>? = null
    private var scope: LifecycleTaskScope? = null
    private var incoming = ConcurrentHashMap<UUID, BuyerDestination>()

    fun enable(plugin: Plugin) {
        shutdown()
        val server = ContractsRuntime.serverName
        if (server != "spawn" && server != "survival") return
        val destinations = incoming
        if (server == "spawn") {
            plugin.server.pluginManager.registerEvents(this, plugin)
            scope = LifecycleTaskScope().also { tasks ->
                // Also covers messages arriving just after the player's backend switch.
                tasks.runTimer(10, 10) {
                    if (destinations.isEmpty()) return@runTimer
                    val now = System.currentTimeMillis()
                    destinations.forEach { id, intent ->
                        if (!intent.fresh(now)) destinations.remove(id, intent)
                        else plugin.server.getPlayer(id)?.let(::arrive)
                    }
                }
            }
        }
        val redis = ContractsRuntime.redis ?: return
        val fields = setOf("player", "group", "sent")
        val codec = BoundedJsonCodec(
            gson = ContractsRuntime.gson, type = BuyerDestination::class.java,
            rootContract = JsonObjectContract(allowedFields = fields, requiredFields = fields),
            bounds = JsonResourceBounds(maxCharacters = 256),
            validate = { message: BuyerDestination -> message.validate() },
        )
        topic = try {
            ValidatedRedisTopic.open(
                redis = redis, channel = "arc:contracts:route:v1", codec = codec,
                originAllowed = { it == "survival" },
                replay = RedisReplayPolicy({ "${it.player}:${it.sent}" }, ttlMillis = 60_000, maxEntries = 2048),
                onMessage = { intent, _ ->
                    if (server == "spawn" && intent.fresh(System.currentTimeMillis()) && destinations.size < 512) {
                        destinations.merge(UUID.fromString(intent.player), intent) { old, next -> if (old.sent > next.sent) old else next }
                    }
                },
            )
        } catch (failure: Exception) {
            // A navigation aid must never prevent an otherwise healthy desk from accepting goods.
            ContractsRuntime.logWarning("Contract travel hints unavailable", failure)
            null
        }
    }

    fun shutdown() {
        HandlerList.unregisterAll(this)
        scope?.close()
        scope = null
        incoming = ConcurrentHashMap()
        val previous = topic
        topic = null
        try { previous?.close() } catch (failure: Exception) {
            ContractsRuntime.logWarning("Contract travel hints could not be retired", failure)
        }
    }

    fun start(player: Player, group: String) {
        if (!player.isOnline || player.isDead || group !in ContractOriginGate.routes().values ||
            BuyerDesk.entries.none { it.group == group }) return
        if (ContractOriginGate.isInOrigin(player)) {
            incoming.remove(player.uniqueId)
            ContractBuyerRoutes.start(player, group)
            return
        }
        val destination = BuyerDestination(player.uniqueId.toString(), group, System.currentTimeMillis())
        val local = ContractsManager.isLeader()
        val channel = topic
        // Preserve the usual /spawn command checks, including event departures and portal warm-up.
        // We only draw a trail after observing the player in the destination world.
        player.chat("/spawn")
        if (local) {
            incoming[player.uniqueId] = destination
            return
        }
        if (channel != null) try {
            channel.publish(destination)
            return
        } catch (failure: Exception) {
            ContractsRuntime.logWarning("Contract travel hint failed", failure)
        }
        player.sendMessage(Component.text("На спавне выберите покупателя ещё раз в меню.", NamedTextColor.YELLOW))
    }

    @EventHandler
    fun onJoin(event: PlayerJoinEvent) = schedule(event.player)

    @EventHandler
    fun onWorld(event: PlayerChangedWorldEvent) = schedule(event.player)

    private fun schedule(player: Player) {
        if (incoming.containsKey(player.uniqueId)) scope?.runLater(2) { arrive(player) }
    }

    private fun arrive(player: Player) {
        if (!player.isOnline || player.isDead || !ContractOriginGate.isInOrigin(player)) return
        val destination = incoming.remove(player.uniqueId) ?: return
        if (destination.fresh(System.currentTimeMillis())) ContractBuyerRoutes.start(player, destination.group)
    }
}
