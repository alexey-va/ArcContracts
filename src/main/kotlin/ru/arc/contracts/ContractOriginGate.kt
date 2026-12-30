package ru.arc.contracts

import net.citizensnpcs.api.CitizensAPI
import net.citizensnpcs.api.npc.NPC
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Authorizes resource contracts from a real click on the configured public
 * Citizens NPC desk. A command or menu can use an existing grant, but cannot
 * create one. Each use rechecks the clicked instance, radius and session TTL.
 */
object ContractOriginGate {
    const val ORIGIN_WORLD = "rc_origin_spawn"

    private data class Settings(
        val npcRoutes: Map<Int, String> = ContractsConfig.DEFAULT_SUBMISSION_NPC_ROUTES,
        val radius: Double = 4.5,
        val ttlMillis: Long = 120_000L,
    )

    internal class Grant(
        val playerId: UUID,
        npc: NPC,
        val group: String,
        val expiresAt: Long,
    ) {
        val npcId = npc.id
        // Citizens owns the instance. A stale grant must not retain a removed desk.
        val clickedNpc = WeakReference(npc)
    }

    private val settings = AtomicReference(Settings())
    private val grants = ConcurrentHashMap<UUID, Grant>()

    internal fun groupForNpc(npcId: Int): String? = settings.get().npcRoutes[npcId]
    internal fun routes(): Map<Int, String> = settings.get().npcRoutes

    fun configure(config: ContractsConfig) {
        settings.set(
            Settings(
                npcRoutes = java.util.Map.copyOf(config.submissionNpcRoutes),
                radius = config.submissionNpcRadius,
                ttlMillis = config.submissionNpcSessionTtl.toMillis(),
            ),
        )
        grants.clear()
    }

    /** Returns true only for the group authorized by the player's NPC click. */
    fun canSubmit(player: Player, group: String): Boolean {
        if (!isInOrigin(player)) return false
        val configured = settings.get()
        val grant = grants[player.uniqueId] ?: return false
        val now = System.currentTimeMillis()
        if (!isGrantUsable(grant, player.uniqueId, null, now) || !isNearConfiguredNpc(player, configured, grant)) {
            grants.remove(player.uniqueId, grant)
            return false
        }
        return grant.group == group
    }

    /** Legacy non-contract inventory paths may retain their world-only guard. */
    internal fun isInOrigin(player: Player): Boolean =
        player.isOnline && player.world.name.equals(ORIGIN_WORLD, ignoreCase = true)

    /** Mints a grant only from the authoritative Citizens right-click event. */
    internal fun grantFromNpcClick(player: Player, npc: NPC, now: Long = System.currentTimeMillis()): Boolean {
        val configured = settings.get()
        val group = configured.npcRoutes[npc.id] ?: return false
        if (!isInOrigin(player)) return false
        val grant = Grant(
            playerId = player.uniqueId,
            npc = npc,
            group = group,
            expiresAt = now + configured.ttlMillis,
        )
        if (!isNearConfiguredNpc(player, configured, grant)) {
            // MONITOR must not mistake a previous grant for this rejected click.
            val previous = grants[player.uniqueId]
            if (previous != null && previous.npcId == grant.npcId) grants.remove(player.uniqueId, previous)
            return false
        }
        grants[player.uniqueId] = grant
        return true
    }

    internal fun revoke(playerId: UUID) {
        grants.remove(playerId)
    }

    internal fun clear() {
        grants.clear()
    }

    internal fun isGrantUsable(grant: Grant?, playerId: UUID, group: String?, now: Long): Boolean =
        grant != null &&
            grant.playerId == playerId &&
            (group == null || grant.group == group) &&
            now < grant.expiresAt

    private fun isNearConfiguredNpc(player: Player, configured: Settings, grant: Grant): Boolean {
        if (configured.npcRoutes[grant.npcId] != grant.group ||
            !Bukkit.getPluginManager().isPluginEnabled("Citizens")
        ) return false
        val npc = runCatching { CitizensAPI.getNPCRegistry().getById(grant.npcId) }.getOrNull() ?: return false
        if (!grant.clickedNpc.refersTo(npc) || !npc.isSpawned) return false
        val entity = npc.entity ?: return false
        if (entity.world.uid != player.world.uid) return false
        return entity.location.distanceSquared(player.location) <= configured.radius * configured.radius
    }
}
