package ru.arc.contracts

/**
 * Presentation only. A nearby player may be looking for work with an empty inventory.
 * Creating a quote and moving items still require the real NPC click and all submission checks.
 */
internal class ContractDeskOffer(
    val itemKey: String,
    val supplied: Map<String, Long> = emptyMap(),
    val accepts: (playerKey: String, policy: () -> ContractRankPolicy) -> Boolean,
)

/** Only uses the worker's validated, immutable view. No inventory, history scans or storage calls. */
internal fun deskOffer(
    definition: ResourceContractDefinition,
    state: ResourceContractState,
    view: ResourceContractView,
    reservedByPlayer: Map<String, Long>,
    weeklyBudget: Long,
    now: Long,
): ContractDeskOffer? {
    val minimum = definition.minSubmissionQuantity.toLong()
    if (!definition.isOpenAt(now) || view.status != ContractStatus.OPEN.label || view.remainingQuantity < minimum) return null
    val budget = minOf(weeklyBudget, view.budgetMinor - view.spentMinor - view.reservedMinor)
    if (budget <= 0) return null
    val supply = view.acceptedQuantity + view.reservedQuantity
    fun fits(policy: ContractRankPolicy) =
        ContractMarketPricing.payoutMinor(definition, supply, minimum, now, policy) <= budget

    // Unit price can only fall along this batch. The first unit at the maximum rank
    // bounds all the others. Only near a limit do we need the real player's rank.
    val priceSensitive = ContractMarketPricing.unitPayoutMinor(
        definition, supply, now, ContractRankPolicy.MAXIMUM,
    ) > budget / minimum
    if (priceSensitive && !fits(ContractRankPolicy.IDENTITY)) return null
    return ContractDeskOffer(view.itemKey, state.perPlayerQuantity) { id, policy ->
        val used = Math.addExact(state.perPlayerQuantity[id] ?: 0L, reservedByPlayer[id] ?: 0L)
        if (view.contributors >= ResourceContractState.MAX_TRACKED_PLAYERS &&
            id !in state.perPlayerQuantity && id !in reservedByPlayer
        ) return@ContractDeskOffer false
        val base = definition.perPlayerQuantityCap
        if (!priceSensitive && base - used >= minimum) return@ContractDeskOffer true
        if (ContractRankPolicy.MAXIMUM.playerCap(base) - used < minimum) return@ContractDeskOffer false
        val rank = policy()
        rank.playerCap(base) - used >= minimum && (!priceSensitive || fits(rank))
    }
}

/** An item, when present, is the last word of the sentence. */
internal data class DeskCard(val line: String, val item: String? = null, val matchesHand: Boolean = false)

/** Match the real held key before replacing the category with a representative icon. */
internal fun requestCard(
    offers: List<ContractDeskOffer>,
    viewer: String,
    group: String,
    hand: String?,
    name: String,
    beat: Long,
    offset: Int = 0,
    itemFirst: Boolean? = null,
    policy: () -> ContractRankPolicy,
): DeskCard? {
    val keys = linkedSetOf<String>()
    fun card(matchesHand: Boolean, supplied: Boolean): DeskCard {
        // The first visible page sets the rhythm for this visit. A slot change only
        // switches which item we advertise, never which beat contains the aside.
        val offersFirst = itemFirst ?: matchesHand
        val part = (beat % 3).toInt()
        val round = beat / 3
        val asideAt = if (offersFirst) 2 else 0
        if (part == asideAt) {
            return DeskCard(deskAside(group, supplied, round, name, offset), matchesHand = matchesHand)
        }
        val order = round * 2 + part - if (offersFirst) 0 else 1
        if (matchesHand) return DeskCard(heldRequest(order, supplied), hand, true)
        return DeskCard(requestVerb(group, order), keys.elementAt((order % keys.size).toInt()))
    }

    var supplied = false
    for (offer in offers) {
        if (!offer.accepts(viewer, policy)) continue
        val returning = (offer.supplied[viewer] ?: 0L) > 0L
        if (hand != null && PaperContractItems.matchesKey(offer.itemKey, hand)) {
            return card(matchesHand = true, supplied = returning)
        }
        supplied = supplied || returning
        keys.add(offer.itemKey)
    }
    if (keys.isEmpty()) return null
    if (keys.remove(PaperContractItems.ANY_RAW_FISH)) {
        PaperContractItems.rawFishKeys.firstOrNull { it !in keys }?.let(keys::add)
    }
    return card(matchesHand = false, supplied = supplied)
}
