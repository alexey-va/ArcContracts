package ru.arc.contracts

import org.bukkit.inventory.ItemStack

internal data class ContractQuickFill(val tray: List<ItemStack?>, val inventory: List<ItemStack?>, val moved: Int)

/** Inventory snapshots are references until changed. Nothing leaves storage until the player closes or sells. */
internal fun contractQuickFill(
    tray: List<ItemStack?>,
    inventory: List<ItemStack?>,
    offers: List<ContractPlannedOffer>,
): ContractQuickFill {
    val result = tray.toMutableList()
    val remaining = inventory.toMutableList()
    val keys = (tray + inventory).map { it?.let(PaperContractItems::keyOf) }
    val available = (tray + inventory).map { it?.amount ?: 0 }.toMutableList()
    var moved = 0
    // Exact orders first so general fish cannot consume a species already assigned to another order.
    for (offer in offers.sortedBy { it.view.contract.itemKey == PaperContractItems.ANY_RAW_FISH }) {
        var needed = offer.quantity
        for (index in keys.indices) {
            if (needed == 0) break
            if (available[index] == 0 || !PaperContractItems.matchesKey(offer.view.contract.itemKey, keys[index])) continue
            val wanted = minOf(needed, available[index])
            if (index < tray.size) {
                available[index] -= wanted
                needed -= wanted
                continue
            }
            val slot = index - tray.size
            val item = remaining[slot] ?: continue
            var taken = 0
            // Preserve model, size, quality and other accepted data; never combine dissimilar variants.
            for (empty in listOf(false, true)) {
                if (taken == wanted) break
                for (target in result.indices) {
                    val current = result[target]
                    if ((current == null) != empty || current != null && !current.isSimilar(item)) continue
                    val count = current?.amount ?: 0
                    val add = minOf(wanted - taken, item.maxStackSize - count)
                    if (add <= 0) continue
                    result[target] = item.clone().also { it.amount = count + add }
                    taken += add
                    if (taken == wanted) break
                }
            }
            if (taken == 0) continue
            available[index] -= taken
            remaining[slot] = if (item.amount == taken) null else item.clone().also { it.amount -= taken }
            moved += taken
            needed -= taken
        }
    }
    return ContractQuickFill(result, remaining, moved)
}
