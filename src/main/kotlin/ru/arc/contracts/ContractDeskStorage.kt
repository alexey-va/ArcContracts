package ru.arc.contracts

import org.bukkit.Bukkit
import org.bukkit.NamespacedKey
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import ru.arc.paper.menu.PaperCloudStorage
import ru.arc.paper.playerstate.NativePaperPlayerDataPersistence
import ru.arc.paper.playerstate.PaperPlayerDataPersistence
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** Offered items and native inventory live in the same player-data save. */
internal class ContractDeskStorage(
    private val player: Player,
    private val group: String,
    private val accepts: (ItemStack) -> Boolean,
    private val persistence: PaperPlayerDataPersistence = NativePaperPlayerDataPersistence,
) : PaperCloudStorage {
    private val key = NamespacedKey("arc", "contract_desk_$group")
    var pending = false
    private var dirty = false
    var recoveryOnly = false
        private set

    /** A previous disconnect or a full inventory must never turn old custody into a sale. */
    fun recover() {
        if (snapshot().all { it == null }) return
        if (!hasNonEmptyCursor()) returnItems()
        recoveryOnly = snapshot().any { it != null }
    }

    fun fill(orders: List<ResourceContractPlayerView>): Int {
        if (pending || recoveryOnly || !currentSession() || hasNonEmptyCursor() || !ContractOriginGate.canSubmit(player, group)) return 0
        val before = snapshot()
        val inventory = player.inventory.storageContents.toList()
        // A manually staged rare item counts, but cannot crowd other goods out of a bulk fill.
        val eligible = inventory.map { it?.takeUnless(PaperContractItems::manualOnly) }
        val offers = deskFillOffers(before, eligible, orders, group)
        if (offers.isEmpty()) return 0
        val transfer = contractQuickFill(before, inventory, offers)
        if (transfer.moved == 0 || !compareAndSet(before, transfer.tray)) return 0
        // Same main-thread commit boundary as a native Shift click. Never touch armor or the off hand.
        transfer.inventory.forEachIndexed { index, item ->
            if (item !== inventory[index]) player.inventory.setItem(index, item)
        }
        persistTransfer()
        return transfer.moved
    }

    // isOnline() alone also succeeds for the previous Player after a fast reconnect.
    fun currentSession(): Boolean = Bukkit.getPlayer(player.uniqueId) === player

    private fun hasNonEmptyCursor(): Boolean {
        val cursor = player.openInventory.cursor
        return !cursor.type.isAir && cursor.amount > 0
    }

    override fun snapshot(): List<ItemStack?> = player.persistentDataContainer.get(key, PersistentDataType.BYTE_ARRAY)
        ?.let(::decodeContractDeskItems) ?: List(ContractDeskLayout.DEPOSIT_CAPACITY) { null }

    override fun compareAndSet(expected: List<ItemStack?>, replacement: List<ItemStack?>): Boolean {
        if (recoveryOnly && replacement.indices.any { i ->
                val item = replacement[i] ?: return@any false
                val old = expected[i]
                old == null || !old.isSimilar(item) || old.amount < item.amount
            }) return false
        if (pending || !currentSession() || replacement.any { item -> item != null &&
                expected.none { it?.isSimilar(item) == true } && !accepts(item) }) return false
        return replace(expected, replacement)
    }

    private fun replace(expected: List<ItemStack?>, replacement: List<ItemStack?>): Boolean {
        if (snapshot() != expected) return false
        require(replacement.size == ContractDeskLayout.DEPOSIT_CAPACITY)
        if (replacement.all { it == null }) player.persistentDataContainer.remove(key)
        else player.persistentDataContainer.set(key, PersistentDataType.BYTE_ARRAY, encodeContractDeskItems(replacement))
        dirty = true
        if (replacement.all { it == null }) recoveryOnly = false
        return true
    }

    /** Called after the cloud chest has synchronously updated native slots/cursor. */
    fun persistTransfer(): Boolean {
        if (!dirty) return false
        persistence.persist(player)
        dirty = false
        return true
    }

    fun returnItems() {
        if (pending || !currentSession()) return
        val before = snapshot()
        if (before.all { it == null }) return
        val remaining = before.map { item -> item?.let { player.inventory.addItem(it.clone()).values.firstOrNull() } }
        check(replace(before, remaining))
        recoveryOnly = remaining.any { it != null }
        persistTransfer()
    }

    fun prepare(itemKey: String, quantity: Int): PreparedContractInventory? {
        if (recoveryOnly || !currentSession() || !pending || !ContractOriginGate.canSubmit(player, group)) return null
        val material = PaperContractItems.material(itemKey) ?: return null
        val before = snapshot()
        val after = before.map { it?.clone() }.toMutableList()
        val payloads = mutableListOf<EscrowedItemPayload>()
        var left = quantity
        // The planner groups repeated variants in first-slot order. Use exactly the same order here.
        val slots = if (ContractItemFamilies.members(itemKey) != null)
            before.indices.groupBy { before[it]?.let(PaperContractItems::keyOf) }.values.flatten()
        else before.indices
        for (slot in slots) {
            if (left == 0) break
            val item = before[slot] ?: continue
            if (!PaperContractItems.matches(item, material, itemKey)) continue
            val take = minOf(left, item.amount)
            payloads += PaperContractItemPayloadCodec.captureVerified(itemKey, item.clone().also { it.amount = take })
            after[slot] = (item.amount - take).takeIf { it > 0 }?.let { amount -> item.clone().also { it.amount = amount } }
            left -= take
        }
        if (quantity <= 0 || left != 0) return null
        if (hasNonEmptyCursor()) return null
        // Native bottom-slot moves do not dirty the desk. Persist their settled
        // before-image before the coordinator records ITEM_REMOVAL_STARTED.
        persistence.persist(player)
        dirty = false
        return object : PreparedContractInventory {
            override val payloads = payloads.toList()
            private var removed = false
            override suspend fun removeExact(canRemove: () -> Boolean): ContractInventoryMutation = onBukkitMain {
                when {
                    removed -> ContractInventoryMutation.Ambiguous
                    !currentSession() || !pending || !ContractOriginGate.canSubmit(player, group) ->
                        ContractInventoryMutation.NotPerformed("desk_unavailable")
                    !canRemove() -> ContractInventoryMutation.NotPerformed("submission_expired")
                    !PaperContractItems.available(itemKey) -> ContractInventoryMutation.NotPerformed("item_provider_unavailable")
                    hasNonEmptyCursor() -> ContractInventoryMutation.NotPerformed("cursor_not_empty")
                    !replace(before, after) -> ContractInventoryMutation.NotPerformed("slot_changed")
                    else -> try {
                        persistTransfer()
                        removed = true
                        ContractInventoryMutation.Confirmed
                    } catch (_: Throwable) { ContractInventoryMutation.Ambiguous }
                }
            }
            override suspend fun restoreExact(): ContractInventoryMutation = onBukkitMain {
                if (!currentSession()) return@onBukkitMain ContractInventoryMutation.NotPerformed("player_offline")
                if (!removed) return@onBukkitMain if (snapshot() == before) ContractInventoryMutation.Confirmed
                    else ContractInventoryMutation.NotPerformed("escrow_not_removed")
                if (hasNonEmptyCursor()) return@onBukkitMain ContractInventoryMutation.NotPerformed("cursor_not_empty")
                if (!replace(after, before)) return@onBukkitMain ContractInventoryMutation.NotPerformed("refund_slot_changed")
                try {
                    persistTransfer()
                    removed = false
                    ContractInventoryMutation.Confirmed
                } catch (_: Throwable) { ContractInventoryMutation.Ambiguous }
            }
        }
    }
}

internal fun encodeContractDeskItems(items: List<ItemStack?>): ByteArray {
    require(items.size == 9 || items.size == ContractDeskLayout.DEPOSIT_CAPACITY)
    return ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use { out ->
        if (items.size == ContractDeskLayout.DEPOSIT_CAPACITY) out.writeInt(-24)
        items.forEach { item ->
            val payload = item?.serializeAsBytes()
            out.writeInt(payload?.size ?: -1)
            if (payload != null) out.write(payload)
        }
    } }.toByteArray()
}

internal fun decodeContractDeskItems(bytes: ByteArray): List<ItemStack?> = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
    require(bytes.size <= 256 * 1024)
    val first = input.readInt()
    val expanded = first == -24
    val items = List(if (expanded) ContractDeskLayout.DEPOSIT_CAPACITY else 9) { slot ->
        val payloadSize = if (!expanded && slot == 0) first else input.readInt()
        if (payloadSize == -1) null else {
            require(payloadSize in 1..65536 && payloadSize <= input.available())
            ItemStack.deserializeBytes(input.readNBytes(payloadSize))
        }
    }
    require(input.available() == 0)
    // Old desks have nine unversioned records. The new negative marker keeps truncation fail-closed.
    items + List(ContractDeskLayout.DEPOSIT_CAPACITY - items.size) { null }
}
