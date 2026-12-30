package ru.arc.contracts

import org.bukkit.inventory.ItemStack

internal data class ContractQuickFill(val tray: List<ItemStack?>, val inventory: List<ItemStack?>, val moved: Int)

/** Repeated fills see the same stock and respect the split shown in the book. */
internal fun contractDeskFill(
    tray: List<ItemStack?>,
    inventory: List<ItemStack?>,
    orders: List<ResourceContractPlayerView>,
    group: String,
    now: Long = System.currentTimeMillis(),
): ContractQuickFill {
    // A manually staged rare item counts, but cannot crowd other goods out of a bulk fill.
    val eligible = inventory.map { it?.takeUnless(PaperContractItems::manualOnly) }
    val stock = tray + eligible
    val local = orders.filter { it.contract.group == group }
    val recommended = ContractOfferPlanner.plan(stock, orders, now, catalogOrder = true)
        .filter { it.view.contract.group == group }
        .ifEmpty {
            // A direct visit is useful even if the book recommended a different buyer.
            if (local.size == orders.size) emptyList() else ContractOfferPlanner.plan(stock, local, now, catalogOrder = true)
        }
    if (recommended.isEmpty()) return ContractQuickFill(tray, inventory, 0)
    var transfer = contractQuickFill(tray, inventory, recommended)
    // An existing tray gets paid first. Consider only what actually fits, not the
    // remaining bag. Trimming a batch may change which exact fish order pays more.
    while (transfer.moved > 0) {
        val quoted = ContractOfferPlanner.plan(transfer.tray, local, now)
        if (quoted.sumOf { it.quantity } == transfer.tray.sumOf { it?.amount ?: 0 }) break
        val smaller = contractQuickFill(tray, inventory, quoted)
        if (smaller.moved >= transfer.moved) break
        transfer = smaller
    }
    return transfer
}

/** Inventory snapshots are references until changed. Nothing leaves storage until the player closes or sells. */
private fun contractQuickFill(
    tray: List<ItemStack?>,
    inventory: List<ItemStack?>,
    offers: List<ContractPlannedOffer>,
): ContractQuickFill {
    // Fill behind existing stacks, even if the player left a hole at the front. First
    // occurrence of each species determines what a shared order will take on Escape.
    val result = tray.filterNotNullTo(mutableListOf<ItemStack?>())
    val firstNew = result.size
    while (result.size < tray.size) result.add(null)
    val keys = (tray + inventory).mapIndexed { index, item ->
        if (index >= tray.size && item != null && PaperContractItems.manualOnly(item)) null
        else item?.let(PaperContractItems::keyOf)
    }
    var packing = TrayPacking(result, inventory.toMutableList(), (tray + inventory).map { it?.amount ?: 0 }.toIntArray())
    // The planner already assigned exact quantities to each family member. Follow its
    // order so scarce space goes to the same sale that was quoted in the book.
    for (offer in offers) {
        val minimum = offer.view.minSubmissionQuantity
        // Keep the last slot free for another order if only part of a minimum fits.
        val next = if (minimum > 1) packing.fork() else packing
        if (next.place(offer, offers, keys) >= minimum) packing = next
    }
    if (packing.moved == 0) return ContractQuickFill(tray, inventory, 0)
    val filled = packing.result
    // An exact order can fill a slot before the shared order gets to it. Keep the
    // original species order in new stacks so the shared order takes the same fish.
    for (offer in offers) {
        val members = ContractItemFamilies.members(offer.view.contract.itemKey) ?: continue
        if (offers.none { it.view.contract.itemKey in members }) continue
        val slots = (firstNew until filled.size).filter { filled[it]?.let(PaperContractItems::keyOf) in members }
        val ordered = slots.map { filled[it] }.sortedBy { keys.indexOf(it?.let(PaperContractItems::keyOf)) }
        slots.forEachIndexed { index, slot -> filled[slot] = ordered[index] }
    }
    return ContractQuickFill(filled, packing.remaining, packing.moved)
}

/** Access to stacks is copy-on-write, so a tentative batch only copies the slot arrays. */
private class TrayPacking(
    val result: MutableList<ItemStack?>,
    val remaining: MutableList<ItemStack?>,
    val available: IntArray,
    var moved: Int = 0,
) {
    fun fork() = TrayPacking(result.toMutableList(), remaining.toMutableList(), available.copyOf(), moved)

    fun place(offer: ContractPlannedOffer, offers: List<ContractPlannedOffer>, keys: List<String?>): Int {
        var needed = offer.quantity
        val portions = offer.items.takeIf { it.isNotEmpty() }?.toMutableMap()
        val members = ContractItemFamilies.members(offer.view.contract.itemKey)
        val sharesTray = members != null && offers.any { it.view.contract.itemKey in members }
        for (index in keys.indices) {
            if (needed == 0) break
            val key = keys[index] ?: continue
            if (available[index] == 0 || !PaperContractItems.matchesKey(offer.view.contract.itemKey, key)) continue
            if (index < result.size) {
                // A manual variant counts too, unless the same desk has a separate order
                // for this family. Then preserve the exact split quoted for both orders.
                val portion = if (sharesTray) portions?.get(key) ?: 0 else needed
                val staged = minOf(needed, available[index], portion)
                portions?.computeIfPresent(key) { _, n -> (n - staged).coerceAtLeast(0) }
                available[index] -= staged
                needed -= staged
                continue
            }
            val portion = if (portions == null) needed else portions[key] ?: continue
            val wanted = minOf(needed, available[index], portion)
            if (wanted == 0) continue
            val slot = index - result.size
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
        return offer.quantity - needed
    }
}
