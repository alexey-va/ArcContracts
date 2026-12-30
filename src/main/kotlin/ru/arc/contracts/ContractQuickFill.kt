package ru.arc.contracts

import org.bukkit.inventory.ItemStack

internal data class ContractQuickFill(val tray: List<ItemStack?>, val inventory: List<ItemStack?>, val moved: Int)

/** Repeated fills see the same stock and respect the split shown in the book. */
internal fun deskFillOffers(
    tray: List<ItemStack?>,
    eligible: List<ItemStack?>,
    orders: List<ResourceContractPlayerView>,
    group: String,
    now: Long = System.currentTimeMillis(),
): List<ContractPlannedOffer> {
    val stock = tray + eligible
    val recommended = ContractOfferPlanner.plan(stock, orders, now).filter { it.view.contract.group == group }
    if (recommended.isNotEmpty()) return recommended
    // A direct visit to a different buyer is still useful when the book has no line for this desk.
    val local = orders.filter { it.contract.group == group }
    return if (local.size == orders.size) emptyList() else ContractOfferPlanner.plan(stock, local, now)
}

/** Inventory snapshots are references until changed. Nothing leaves storage until the player closes or sells. */
internal fun contractQuickFill(
    tray: List<ItemStack?>,
    inventory: List<ItemStack?>,
    offers: List<ContractPlannedOffer>,
): ContractQuickFill {
    val result = tray.toMutableList()
    val remaining = inventory.toMutableList()
    val keys = (tray + inventory).mapIndexed { index, item ->
        if (index >= tray.size && item != null && PaperContractItems.manualOnly(item)) null
        else item?.let(PaperContractItems::keyOf)
    }
    val available = (tray + inventory).map { it?.amount ?: 0 }.toMutableList()
    var moved = 0
    // Assign exact orders before shared families. A stack can only be used once.
    for (offer in offers.sortedBy { ContractItemFamilies.members(it.view.contract.itemKey) != null }) {
        var needed = offer.quantity
        val portions = offer.items.takeIf { it.isNotEmpty() }?.toMutableMap()
        for (index in keys.indices) {
            if (needed == 0) break
            val key = keys[index] ?: continue
            if (available[index] == 0 || !PaperContractItems.matchesKey(offer.view.contract.itemKey, key)) continue
            if (index < tray.size) {
                // Anything already on the desk counts, including a different species placed by hand.
                val staged = minOf(needed, available[index])
                portions?.computeIfPresent(key) { _, n -> (n - staged).coerceAtLeast(0) }
                available[index] -= staged
                needed -= staged
                continue
            }
            val portion = if (portions == null) needed else portions[key] ?: continue
            val wanted = minOf(needed, available[index], portion)
            if (wanted == 0) continue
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
            portions?.set(key, portion - taken)
            available[index] -= taken
            remaining[slot] = if (item.amount == taken) null else item.clone().also { it.amount -= taken }
            moved += taken
            needed -= taken
        }
    }
    return ContractQuickFill(result, remaining, moved)
}
