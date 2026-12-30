package ru.arc.contracts

import net.citizensnpcs.api.event.NPCRightClickEvent
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent

/** Bridges the verified Citizens click into the transient contract desk grant. */
class ContractNpcAccessListener : Listener {
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onNpcRightClick(event: NPCRightClickEvent) {
        val player = event.clicker
        // Mateo's shift belongs to ArcOrigin, regardless of listener registration order.
        if (player.isSneaking && ContractOriginGate.groupForNpc(event.npc.id) == "food_orders") {
            ContractOriginGate.revoke(player.uniqueId)
            return
        }
        // Complete the grant before any optional Citizens command runs.
        ContractOriginGate.grantFromNpcClick(player, event.npc)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    fun revokeCancelledNpcClick(event: NPCRightClickEvent) {
        val player = event.clicker
        if (event.isCancelled) {
            ContractOriginGate.revoke(player.uniqueId)
            return
        }
        val npcId = event.npc.id
        val group = ContractOriginGate.groupForNpc(npcId) ?: return
        if (!ContractOriginGate.canSubmit(player, group)) return
        if (ContractBuyerRoutes.isActive(player, group)) ContractBuyerRoutes.stop(player)

        // The job desk or machine shop owns the first menu. Its hand-in button uses this grant.
        val sharedDesk = (npcId == 390 && group == "guild_orders") ||
            (npcId == 439 && group == "food_orders") || (npcId == 465 && group == "furniture_orders")
        if (sharedDesk && event.isDelayedCancellation &&
            event.npc.data().get<Any>("arc-origin-contract-desk-click") === event
        ) return
        NpcContractDepositGui.open(player, group)
    }

    @EventHandler
    fun onPlayerQuit(event: PlayerQuitEvent) {
        ContractOriginGate.revoke(event.player.uniqueId)
    }
}
