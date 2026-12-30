package ru.arc.contracts

import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.SuspiciousStewMeta
import ru.arc.core.Tasks
import ru.arc.paper.playerstate.NativePaperPlayerDataPersistence
import ru.arc.paper.playerstate.PaperPlayerDataPersistence
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/** Only verified order items may enter escrow. */
class PaperContractInventoryGateway(
    private val persistence: PaperPlayerDataPersistence = NativePaperPlayerDataPersistence,
    private val playerLookup: (UUID) -> Player? = Bukkit::getPlayer,
) : ContractInventoryGateway {
    override suspend fun prepare(
        playerId: String,
        itemKey: String,
        quantity: Int,
    ): PreparedContractInventory? = prepareInternal(playerId, itemKey, quantity, contractGroup = null)

    override suspend fun prepare(
        playerId: String,
        itemKey: String,
        quantity: Int,
        contractGroup: String,
    ): PreparedContractInventory? = prepareInternal(playerId, itemKey, quantity, contractGroup)

    override suspend fun prepareFromSlots(
        playerId: String, itemKey: String, quantity: Int, contractGroup: String, slots: Set<Int>,
    ): PreparedContractInventory? = prepareInternal(playerId, itemKey, quantity, contractGroup, slots)

    private suspend fun prepareInternal(
        playerId: String,
        itemKey: String,
        quantity: Int,
        contractGroup: String?,
        sourceSlots: Set<Int>? = null,
    ): PreparedContractInventory? =
        onBukkitMain {
            val uuid = runCatching { UUID.fromString(playerId) }.getOrNull() ?: return@onBukkitMain null
            val player = playerLookup(uuid)?.takeIf { it.isOnline } ?: return@onBukkitMain null
            if (contractGroup != null) {
                if (!ContractOriginGate.canSubmit(player, contractGroup)) return@onBukkitMain null
            } else if (!ContractOriginGate.isInOrigin(player)) {
                return@onBukkitMain null
            }
            val material = PaperContractItems.material(itemKey) ?: return@onBukkitMain null
            require(quantity in 1..EscrowedItemPayload.MAX_ITEM_QUANTITY) { "Invalid contract inventory quantity" }
            require(sourceSlots == null || sourceSlots.isNotEmpty() && sourceSlots.all { it in 0..35 })

            var remaining = quantity
            val slots = mutableListOf<PaperContractSlotPlan>()
            player.inventory.storageContents.forEachIndexed { slot, stack ->
                if (remaining == 0 || sourceSlots != null && slot !in sourceSlots ||
                    stack == null || !PaperContractItems.matches(stack, material, itemKey)) {
                    return@forEachIndexed
                }
                val take = minOf(stack.amount, remaining)
                val removed = stack.clone().also { it.amount = take }
                slots +=
                    PaperContractSlotPlan(
                        slot = slot,
                        removeQuantity = take,
                        beforeBytes = stack.serializeAsBytes(),
                        payload = PaperContractItemPayloadCodec.captureVerified(itemKey, removed),
                    )
                remaining -= take
            }
            if (remaining != 0 || slots.isEmpty()) return@onBukkitMain null
            PaperPreparedContractInventory(uuid, playerLookup, slots, persistence, contractGroup)
        }

}

internal object PaperContractItems {
    const val ANY_RAW_FISH = "arc:any_raw_fish"
    const val CUSTOM_HARVEST = "arc:custom_harvest"
    const val CUSTOM_CATCH = "arc:custom_catch"
    val rawFishKeys = setOf("minecraft:cod", "minecraft:salmon", "minecraft:tropical_fish", "minecraft:pufferfish")
    private val kitchenBases = setOf(Material.APPLE, Material.BREAD, Material.COOKIE, Material.COOKED_CHICKEN,
        Material.COOKED_MUTTON, Material.GOLDEN_APPLE, Material.DRIED_KELP, Material.MUTTON, Material.WHEAT)
    private val manual = setOf(Material.GOLDEN_APPLE, Material.ENCHANTED_GOLDEN_APPLE, Material.GOLDEN_CARROT,
        Material.NETHERITE_INGOT, Material.NETHERITE_SCRAP)

    // The rare tomato is an APPLE model, distinct from a regular gold-quality crop.
    fun manualOnly(stack: ItemStack): Boolean = stack.type in manual ||
        stack.type == Material.APPLE && stack.hasItemMeta() &&
        harvest.read { HarvestItems.model(stack) } == HarvestItems.GOLDEN_TOMATO

    fun manualOnly(itemKey: String): Boolean = itemKey.startsWith("minecraft:") && material(itemKey) in manual

    private val harvest = ContractFoodProvider("ItemsAdder", "dev.lone.itemsadder.api.CustomStack") { HarvestItems.ready() }

    fun material(itemKey: String): Material? {
        if (itemKey == CUSTOM_CATCH) return Material.COD
        if (itemKey == CUSTOM_HARVEST || itemKey == ContractKitchen.PRODUCE) return Material.APPLE
        if (itemKey == ContractKitchen.PREPARED) return Material.BREAD
        val key = ContractItemFamilies.members(itemKey)?.first() ?: itemKey
        if (!key.startsWith("minecraft:")) return null
        val material = Material.matchMaterial(key.substringAfter(':')) ?: return null
        return material.takeIf { it.isItem && !it.isAir }
    }

    fun available(itemKey: String): Boolean = when (itemKey) {
        CUSTOM_HARVEST, ContractKitchen.PRODUCE, ContractKitchen.PREPARED -> harvest.available()
        else -> true
    }

    /** A validated variant is a model identifier only. Never copy a player's metadata to a display. */
    fun previewKey(stack: ItemStack, acceptedKey: String?): String? = when (acceptedKey) {
        CUSTOM_HARVEST, ContractKitchen.PRODUCE, ContractKitchen.PREPARED ->
            harvest.read { HarvestItems.model(stack) } ?: acceptedKey
        CUSTOM_CATCH -> CatchItems.model(stack)?.let { "$CUSTOM_CATCH/$it" } ?: acceptedKey
        else -> acceptedKey
    }

    /** Used only by the packet display. Never create an item for a player's inventory here. */
    fun preview(itemKey: String): ItemStack? = when {
        itemKey.startsWith("customcrops:") || ContractKitchen.group(itemKey) != null ->
            harvest.read { HarvestItems.preview(itemKey) }
        itemKey == ContractKitchen.PREPARED -> harvest.read { HarvestItems.preview(ContractKitchen.BREAD) }
        itemKey == ContractKitchen.PRODUCE -> harvest.read { HarvestItems.preview(ContractKitchen.FRUIT) }
        itemKey.startsWith("$CUSTOM_CATCH/") -> itemKey.substringAfter('/').toIntOrNull()?.let(CatchItems::preview)
        itemKey == CUSTOM_HARVEST -> harvest.read { HarvestItems.preview() }
        itemKey == CUSTOM_CATCH -> CatchItems.preview()
        else -> material(itemKey)?.let(::ItemStack)
    }

    fun keyOf(stack: ItemStack): String? = when {
        stack.type.isAir || stack.amount <= 0 -> null
        stack.isSimilar(ItemStack(stack.type, stack.amount)) -> stack.type.key.toString()
        stack.type == Material.SUSPICIOUS_STEW && plainStew(stack) -> stack.type.key.toString()
        stack.type in kitchenBases -> harvest.read { HarvestItems.order(stack) }
        stack.type == Material.COD && CatchItems.accepts(stack) -> CUSTOM_CATCH
        else -> null
    }

    // A real crafted stew carries a flower effect. Compare the rest of the original stack unchanged.
    private fun plainStew(stack: ItemStack): Boolean {
        val copy = stack.clone()
        val meta = copy.itemMeta as? SuspiciousStewMeta ?: return false
        if (!meta.clearCustomEffects()) return false
        copy.itemMeta = meta
        return copy.isSimilar(ItemStack(Material.SUSPICIOUS_STEW))
    }

    fun matches(stack: ItemStack, material: Material, itemKey: String): Boolean {
        if (stack.type != material && !matchesKey(itemKey, stack.type.key.toString()) &&
            itemKey != ContractKitchen.PREPARED && itemKey != ContractKitchen.PRODUCE) return false
        return matchesKey(itemKey, keyOf(stack))
    }

    fun matchingOrders(offered: ItemStack, orders: List<ResourceContractPlayerView>) = matchingOrders(keyOf(offered), orders)

    fun matchingOrders(key: String?, orders: List<ResourceContractPlayerView>) =
        orders.filter { matchesKey(it.contract.itemKey, key) }

    fun matchesKey(orderKey: String, stackKey: String?): Boolean =
        ContractItemFamilies.members(orderKey)?.contains(stackKey) ?: (orderKey == stackKey)

    fun countMatching(player: Player, itemKey: String): Int {
        check(Bukkit.isPrimaryThread()) { "Contract inventory count must run on the Bukkit main thread" }
        val material = material(itemKey) ?: return 0
        return player.inventory.storageContents
            .asSequence()
            .filterNotNull()
            .filter { matches(it, material, itemKey) }
            .sumOf(ItemStack::getAmount)
    }
}

private data class PaperContractSlotPlan(
    val slot: Int,
    val removeQuantity: Int,
    val beforeBytes: ByteArray,
    val payload: EscrowedItemPayload,
)

private class PaperPreparedContractInventory(
    private val playerId: UUID,
    private val playerLookup: (UUID) -> Player?,
    private val slots: List<PaperContractSlotPlan>,
    private val persistence: PaperPlayerDataPersistence,
    private val contractGroup: String?,
) : PreparedContractInventory {
    override val payloads: List<EscrowedItemPayload> = slots.map { it.payload }
    private var removed = false

    override suspend fun removeExact(canRemove: () -> Boolean): ContractInventoryMutation =
        onBukkitMain {
            if (removed) return@onBukkitMain ContractInventoryMutation.Ambiguous
            val player = playerLookup(playerId)?.takeIf { it.isOnline }
                ?: return@onBukkitMain ContractInventoryMutation.NotPerformed("player_offline")
            val gateOpen = if (contractGroup != null) {
                ContractOriginGate.canSubmit(player, contractGroup)
            } else {
                ContractOriginGate.isInOrigin(player)
            }
            if (!gateOpen) {
                return@onBukkitMain ContractInventoryMutation.NotPerformed("outside_origin")
            }
            if (!PaperContractItems.available(payloads.first().itemKey)) {
                return@onBukkitMain ContractInventoryMutation.NotPerformed("item_provider_unavailable")
            }
            val inventory = player.inventory
            if (slots.any { plan -> !inventory.getItem(plan.slot).sameBytes(plan.beforeBytes) }) {
                return@onBukkitMain ContractInventoryMutation.NotPerformed("slot_changed")
            }

            if (!canRemove()) return@onBukkitMain ContractInventoryMutation.NotPerformed("submission_expired")

            try {
                slots.forEach { plan ->
                    val current = requireNotNull(inventory.getItem(plan.slot))
                    val remaining = current.amount - plan.removeQuantity
                    require(remaining >= 0) { "Contract slot underflow" }
                    if (remaining == 0) {
                        inventory.setItem(plan.slot, null)
                    } else {
                        inventory.setItem(plan.slot, current.clone().also { it.amount = remaining })
                    }
                }
                if (slots.any { plan -> !inventory.getItem(plan.slot).isExpectedAfterRemoval(plan) }) {
                    return@onBukkitMain ContractInventoryMutation.Ambiguous
                }
                // Persist native inventory before the durable journal can advance to payment.
                // A failed save has an unknown outcome and must not trigger a blind refund.
                persistence.persist(player)
                removed = true
                ContractInventoryMutation.Confirmed
            } catch (_: Throwable) {
                ContractInventoryMutation.Ambiguous
            }
        }

    override suspend fun restoreExact(): ContractInventoryMutation =
        onBukkitMain {
            val player = playerLookup(playerId)?.takeIf { it.isOnline }
                ?: return@onBukkitMain ContractInventoryMutation.NotPerformed("player_offline")
            val inventory = player.inventory
            if (!removed) {
                return@onBukkitMain if (slots.all { inventory.getItem(it.slot).sameBytes(it.beforeBytes) }) {
                    ContractInventoryMutation.Confirmed
                } else {
                    ContractInventoryMutation.NotPerformed("escrow_not_removed")
                }
            }
            if (slots.any { plan -> !inventory.getItem(plan.slot).isExpectedAfterRemoval(plan) }) {
                return@onBukkitMain ContractInventoryMutation.NotPerformed("refund_slot_changed")
            }

            try {
                slots.forEach { plan -> inventory.setItem(plan.slot, ItemStack.deserializeBytes(plan.beforeBytes)) }
                if (slots.any { plan -> !inventory.getItem(plan.slot).sameBytes(plan.beforeBytes) }) {
                    return@onBukkitMain ContractInventoryMutation.Ambiguous
                }
                // REFUNDED must not outlive the restored inventory after a process crash.
                persistence.persist(player)
                removed = false
                ContractInventoryMutation.Confirmed
            } catch (_: Throwable) {
                ContractInventoryMutation.Ambiguous
            }
        }

    private fun ItemStack?.isExpectedAfterRemoval(plan: PaperContractSlotPlan): Boolean {
        val before = runCatching { ItemStack.deserializeBytes(plan.beforeBytes) }.getOrNull() ?: return false
        val expectedAmount = before.amount - plan.removeQuantity
        return if (expectedAmount == 0) {
            this == null || type.isAir
        } else {
            sameBytes(before.clone().also { it.amount = expectedAmount }.serializeAsBytes())
        }
    }
}

private fun ItemStack?.sameBytes(expected: ByteArray): Boolean =
    this != null && runCatching { serializeAsBytes().contentEquals(expected) }.getOrDefault(false)

internal suspend fun <T> onBukkitMain(block: () -> T): T {
    if (Bukkit.isPrimaryThread()) return block()
    return suspendCancellableCoroutine { continuation ->
        try {
            Tasks.scheduler.runSync(
                Runnable {
                    if (!continuation.isActive) return@Runnable
                    try {
                        continuation.resume(block())
                    } catch (failure: Throwable) {
                        continuation.resumeWithException(failure)
                    }
                },
            )
        } catch (failure: Throwable) {
            if (continuation.isActive) continuation.resumeWithException(failure)
        }
    }
}
