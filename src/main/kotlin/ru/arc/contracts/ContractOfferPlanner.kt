package ru.arc.contracts

import org.bukkit.inventory.ItemStack
import java.math.BigInteger

internal data class ContractPlannedOffer(
    val view: ResourceContractPlayerView,
    val quantity: Int,
    val payoutMinor: Long,
)

/** One read-only allocation for the book, the desk preview and quick fill. Only the coordinator can sell. */
internal object ContractOfferPlanner {
    fun plan(
        stacks: List<ItemStack?>,
        orders: List<ResourceContractPlayerView>,
        now: Long = System.currentTimeMillis(),
    ): List<ContractPlannedOffer> {
        val result = linkedMapOf<String, ContractPlannedOffer>()
        val stock = linkedMapOf<String, Int>()
        for (stack in stacks) {
            val key = stack?.let(PaperContractItems::keyOf) ?: continue
            stock[key] = (stock[key] ?: 0) + stack.amount
        }
        var budget = orders.firstOrNull()?.weeklyBudgetMinor ?: return emptyList()
        val open = orders.filter {
            it.acceptsPlayer && it.contract.status == ContractStatus.OPEN.label &&
                now in it.contract.windowStartsAt until it.contract.windowEndsAt &&
                PaperContractItems.available(it.contract.itemKey)
        }
        // Consume each stack once, including fish that match both a species order and the catch-all.
        // Price subsequent batches with their own marginal supply and remaining quotas.
        while (budget > 0) {
            val next = choose(stock, open) { view, available ->
                val previous = result[view.contract.id]
                val count = previous?.quantity?.toLong() ?: 0L
                val paid = previous?.payoutMinor ?: 0L
                val contract = view.contract
                val remaining = minOf(budget, contract.budgetMinor - contract.spentMinor - contract.reservedMinor - paid)
                if (remaining <= 0) return@choose null
                val adjusted = view.copy(
                    contract = contract.copy(
                        remainingQuantity = contract.remainingQuantity - count,
                        budgetMinor = remaining, spentMinor = 0, reservedMinor = 0,
                    ),
                    playerRemainingQuantity = view.playerRemainingQuantity - count,
                    pricingSupply = view.pricingSupply + count,
                )
                val selected = nextBatch(adjusted, available)
                if (!selected.canSubmit) null else ContractPlannedOffer(view, selected.selected, selected.payoutMinor)
            } ?: break
            val order = next.view.contract
            val previous = result[order.id]
            result[order.id] = if (previous == null) next else previous.copy(
                quantity = previous.quantity + next.quantity,
                payoutMinor = Math.addExact(previous.payoutMinor, next.payoutMinor),
            )
            budget -= next.payoutMinor
            var left = next.quantity
            for (entry in stock.entries) {
                if (!PaperContractItems.matchesKey(order.itemKey, entry.key)) continue
                val used = minOf(entry.value, left)
                entry.setValue(entry.value - used)
                left -= used
                if (left == 0) break
            }
            check(left == 0)
        }
        return result.values.toList()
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

    /** Keep desk order, comparing all overlapping fish orders before a generic one takes a valuable species. */
    fun choose(
        stock: Map<String, Int>,
        orders: List<ResourceContractPlayerView>,
        quote: (ResourceContractPlayerView, Int) -> ContractPlannedOffer?,
    ): ContractPlannedOffer? {
        var checkedFish = false
        for ((key, amount) in stock) {
            if (amount <= 0) continue
            val fish = key in PaperContractItems.rawFishKeys
            if (fish && checkedFish) continue
            if (fish) checkedFish = true
            var best: ContractPlannedOffer? = null
            for (order in orders) {
                val kind = order.contract.itemKey
                val available = when {
                    fish && kind == PaperContractItems.ANY_RAW_FISH -> PaperContractItems.rawFishKeys.sumOf { stock[it] ?: 0 }
                    fish && kind in PaperContractItems.rawFishKeys -> stock[kind] ?: 0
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
        return if (left != right) left > right else view.contract.itemKey != PaperContractItems.ANY_RAW_FISH &&
            other.view.contract.itemKey == PaperContractItems.ANY_RAW_FISH
    }
}
