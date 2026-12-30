package ru.arc.contracts

import org.bukkit.inventory.ItemStack
import java.math.BigInteger

internal data class ContractPlannedOffer(
    val view: ResourceContractPlayerView,
    val quantity: Int,
    val payoutMinor: Long,
    /** Actual item keys consumed by a family order, across all its batches. Empty for an exact order. */
    val items: Map<String, Int> = emptyMap(),
)

/** One read-only allocation for the book, the desk preview and quick fill. Only the coordinator can sell. */
internal object ContractOfferPlanner {
    fun plan(
        stacks: List<ItemStack?>,
        orders: List<ResourceContractPlayerView>,
        now: Long = System.currentTimeMillis(),
        catalogOrder: Boolean = false,
    ): List<ContractPlannedOffer> {
        val result = linkedMapOf<String, ContractPlannedOffer>()
        var budget = orders.firstOrNull()?.weeklyBudgetMinor ?: return emptyList()
        val open = orders.filter {
            it.acceptsPlayer && it.contract.status == ContractStatus.OPEN.label &&
                now in it.contract.windowStartsAt until it.contract.windowEndsAt &&
                PaperContractItems.available(it.contract.itemKey)
        }
        val stock = stockForPlan(stacks, open, catalogOrder)
        val original = open.associateBy { it.contract.id }
        // Keep the eligible alternatives for this material. The live desk's quote callback still runs only once.
        while (budget > 0) {
            val candidates = mutableListOf<ContractPlannedOffer>()
            val next = choose(stock, open) { view, available ->
                val adjusted = view.after(result[view.contract.id], budget) ?: return@choose null
                val selected = nextBatch(adjusted, available)
                if (!selected.canSubmit) null else ContractPlannedOffer(adjusted, selected.selected, selected.payoutMinor)
                    .also(candidates::add)
            } ?: break
            for (batch in splitRemainder(next, candidates, stock, budget) ?: listOf(next)) {
                val id = batch.view.contract.id
                val previous = result[id]
                result[id] = ContractPlannedOffer(
                    original.getValue(id),
                    (previous?.quantity ?: 0) + batch.quantity,
                    Math.addExact(previous?.payoutMinor ?: 0L, batch.payoutMinor),
                    consume(stock, batch, candidates, previous?.items.orEmpty()),
                )
                budget -= batch.payoutMinor
            }
        }
        return result.values.toList()
    }

    private fun stockForPlan(
        stacks: List<ItemStack?>,
        orders: List<ResourceContractPlayerView>,
        catalogOrder: Boolean,
    ): MutableMap<String, Int> {
        val totals = linkedMapOf<String, Int>()
        for (stack in stacks) {
            val key = stack?.let(PaperContractItems::keyOf) ?: continue
            totals[key] = (totals[key] ?: 0) + stack.amount
        }
        // The physical tray follows the player's slots. For inventory suggestions, moving a
        // stack to the front must not reassign the budget. Retain slot order within a family.
        if (!catalogOrder) return totals
        fun kind(key: String) = ContractItemFamilies.family(key) ?: key
        val byKind = totals.entries.groupBy { kind(it.key) }
        val ordered = linkedMapOf<String, Int>()
        for (order in orders) {
            for ((key, count) in byKind[kind(order.contract.itemKey)].orEmpty()) ordered[key] = count
        }
        return ordered
    }

    private fun ResourceContractPlayerView.after(previous: ContractPlannedOffer?, budget: Long): ResourceContractPlayerView? {
        val count = previous?.quantity?.toLong() ?: 0L
        val remaining = contract.budgetMinor - contract.spentMinor - contract.reservedMinor - (previous?.payoutMinor ?: 0L)
        if (remaining <= 0 || budget <= 0) return null
        return copy(
            contract = contract.copy(
                remainingQuantity = contract.remainingQuantity - count,
                budgetMinor = remaining, spentMinor = 0, reservedMinor = 0,
            ),
            weeklyBudgetMinor = minOf(weeklyBudgetMinor, budget),
            playerRemainingQuantity = playerRemainingQuantity - count,
            pricingSupply = pricingSupply + count,
        )
    }

    /** Try only the other buyer's minimum, and only when the greedy batch would strand the remainder. */
    private fun splitRemainder(
        first: ContractPlannedOffer,
        candidates: List<ContractPlannedOffer>,
        stock: Map<String, Int>,
        budget: Long,
    ): List<ContractPlannedOffer>? {
        if (candidates.size < 2) return null
        val order = first.view.contract
        val available = stock[order.itemKey] ?: return null
        val left = available - first.quantity
        if (left <= 0 || candidates.any { it.view.contract.itemKey != order.itemKey }) return null
        if (candidates.any { it !== first && it.view.minSubmissionQuantity <= left }) return null
        if (left >= first.view.minSubmissionQuantity) {
            val rest = first.view.after(first, budget - first.payoutMinor)
            if (rest != null && ContractQuantitySelector.select(rest, rest.minSubmissionQuantity).canSubmit) return null
        }
        var best = first.payoutMinor
        var split: List<ContractPlannedOffer>? = null
        for (other in candidates) {
            if (other.view.contract.group == order.group) continue
            val minimum = other.view.minSubmissionQuantity
            val keep = available - minimum
            if (keep < first.view.minSubmissionQuantity) continue
            val reduced = ContractQuantitySelector.select(first.view, keep)
            val second = ContractQuantitySelector.select(other.view, minimum)
            if (reduced.selected != keep || second.selected != minimum || second.payoutMinor > budget - reduced.payoutMinor) continue
            val total = reduced.payoutMinor + second.payoutMinor
            if (total <= best) continue
            best = total
            split = listOf(
                first.copy(quantity = keep, payoutMinor = reduced.payoutMinor),
                other.copy(quantity = minimum, payoutMinor = second.payoutMinor),
            )
        }
        return split
    }

    /** Keep exact orders at other desks possible. Within one desk, match escrow's first-slot order. */
    private fun consume(
        stock: MutableMap<String, Int>,
        batch: ContractPlannedOffer,
        candidates: List<ContractPlannedOffer>,
        prior: Map<String, Int>,
    ): Map<String, Int> {
        val order = batch.view.contract
        val members = ContractItemFamilies.members(order.itemKey)
        if (members == null) {
            val remaining = stock.getValue(order.itemKey) - batch.quantity
            check(remaining >= 0)
            stock[order.itemKey] = remaining
            return emptyMap()
        }
        val reserved = mutableMapOf<String, Int>()
        for (other in candidates) {
            val exact = other.view.contract
            if (exact.group == order.group || exact.itemKey !in members) continue
            reserved[exact.itemKey] = (reserved[exact.itemKey] ?: 0) + other.quantity
        }
        val keys = stock.keys.filter { it in members }
        val items = prior.toMutableMap()
        var left = batch.quantity
        fun take(key: String, keep: Int) {
            val count = stock.getValue(key)
            val used = minOf(left, count - keep)
            if (used <= 0) return
            stock[key] = count - used
            items[key] = (items[key] ?: 0) + used
            left -= used
        }
        if (reserved.isEmpty()) {
            for (key in keys) take(key, 0)
        } else {
            // Use unclaimed variants, then any surplus, before touching a competing buyer's stock.
            for (key in keys) if (key !in reserved) take(key, 0)
            val shared = reserved.keys.sorted()
            for (key in shared) take(key, reserved.getValue(key))
            for (key in shared) take(key, 0)
        }
        check(left == 0)
        return items
    }

    /** Leave a legal last batch when possible, e.g. 481 + 32 instead of 512 + 1. */
    fun nextBatch(view: ResourceContractPlayerView, available: Int): ContractQuantitySelection {
        val maximum = view.maxSubmissionQuantity
        if (available <= maximum) return ContractQuantitySelector.select(view, available)
        // The native tray holds 1,536 normal items and the player inventory holds 2,304.
        // Quick fill also considers the already staged items. Price at most one inventory ahead.
        val upper = minOf(available, 2_304)
        val whole = ContractQuantitySelector.select(view.copy(maxSubmissionQuantity = upper), upper)
        if (whole.selected <= maximum) return whole
        val laterBatches = (whole.selected - 1) / maximum
        val first = whole.selected - laterBatches * view.minSubmissionQuantity
        val requested = if (first < view.minSubmissionQuantity) maximum else minOf(first, maximum)
        return ContractQuantitySelector.select(view, requested)
    }

    /** Compare every exact and shared order for a family before consuming any of its stock. */
    fun choose(
        stock: Map<String, Int>,
        orders: List<ResourceContractPlayerView>,
        quote: (ResourceContractPlayerView, Int) -> ContractPlannedOffer?,
    ): ContractPlannedOffer? {
        val checked = mutableSetOf<String>()
        for ((key, amount) in stock) {
            if (amount <= 0) continue
            val family = ContractItemFamilies.family(key)
            if (family != null && !checked.add(family)) continue
            val members = family?.let(ContractItemFamilies::members)
            var best: ContractPlannedOffer? = null
            for (order in orders) {
                val kind = order.contract.itemKey
                val available = when {
                    members != null && kind == family -> members.sumOf { stock[it] ?: 0 }
                    members != null && kind in members -> stock[kind] ?: 0
                    kind == key -> amount
                    else -> continue
                }
                if (available < order.minSubmissionQuantity) continue
                val candidate = quote(order, available) ?: continue
                if (best == null || candidate.preferredTo(best)) best = candidate
            }
            if (best != null) return best
        }
        return null
    }

    private fun ContractPlannedOffer.preferredTo(other: ContractPlannedOffer): Boolean {
        val left = BigInteger.valueOf(payoutMinor) * BigInteger.valueOf(other.quantity.toLong())
        val right = BigInteger.valueOf(other.payoutMinor) * BigInteger.valueOf(quantity.toLong())
        return if (left != right) left > right else ContractItemFamilies.members(view.contract.itemKey) == null &&
            ContractItemFamilies.members(other.view.contract.itemKey) != null
    }
}
