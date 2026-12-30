package ru.arc.contracts

import dev.lone.itemsadder.api.CustomStack
import dev.lone.itemsadder.api.ItemsAdder
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import net.kyori.adventure.nbt.BinaryTagIO
import net.kyori.adventure.nbt.CompoundBinaryTag
import net.kyori.adventure.text.Component
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.junit.jupiter.api.Test
import ru.arc.paper.playerstate.PaperPlayerDataPersistence
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.io.ByteArrayOutputStream

private val testId = NamespacedKey("fixture", "id")

@Suppress("DEPRECATION")
private fun harvestReady(ready: Boolean) {
    every { ItemsAdder.areItemsLoaded() } returns ready
}

internal fun crop(id: String, amount: Int = 1) = ItemStack(Material.APPLE, amount).apply {
    editMeta {
        it.customName(Component.text("Помидор"))
        it.persistentDataContainer.set(testId, PersistentDataType.STRING, id)
    }
}

internal fun withHarvest(paper: MockBukkitTestRuntime, block: () -> Unit) {
    paper.createSimplePlugin("ItemsAdder")
    val registered = mutableMapOf<String, CustomStack>()
    fun prototype(id: String) = registered.getOrPut(id) {
        mockk<CustomStack> {
            every { namespacedID } returns id
            every { itemStack } returns crop(id)
        }
    }
    mockkStatic(CustomStack::class, ItemsAdder::class)
    try {
        harvestReady(true)
        every { CustomStack.byItemStack(any()) } answers {
            firstArg<ItemStack>().itemMeta.persistentDataContainer.get(testId, PersistentDataType.STRING)?.let(::prototype)
        }
        every { CustomStack.getInstance(any()) } answers { prototype(firstArg()) }
        block()
    } finally { unmockkStatic(CustomStack::class, ItemsAdder::class) }
}

class ContractFoodItemsTest {
    @Test
    fun `retired food never becomes its vanilla base or a harvest even with a registered prototype`() {
        MockBukkitTestRuntime.open().use { paper ->
            val loaf = crop("food_and_produce:bread_loaf", 2).withType(Material.BREAD)
            val cookie = crop("food_and_produce:apple_pie", 3).withType(Material.COOKIE)
            val flour = crop("food_and_produce:flour", 4).withType(Material.DRIED_KELP)
            val crops = listOf("corn_cob", "rice", "lettuce", "onion", "pepper", "vanilla_pod", "new_food").map {
                crop("food_and_produce:$it").withType(Material.WHEAT)
            }
            val goods = listOf(loaf, cookie, flour, crop("food_and_produce:strawberry")) + crops
            val player = paper.addPlayer("Baker")
            (goods + listOf(ItemStack(Material.BREAD, 7), ItemStack(Material.WHEAT, 9)))
                .forEachIndexed(player.inventory::setItem)
            PaperContractItems.keyOf(loaf) shouldBe null
            withHarvest(paper) {
                for (stack in goods) {
                    val id = requireNotNull(stack.itemMeta.persistentDataContainer.get(testId, PersistentDataType.STRING))
                    val proto = requireNotNull(CustomStack.getInstance(id))
                    every { proto.itemStack } returns stack.asOne()
                    PaperContractItems.keyOf(stack) shouldBe null
                    PaperContractItems.matches(stack, stack.type, stack.type.key.toString()) shouldBe false
                    PaperContractItems.preview(id) shouldBe null
                }
                for (key in listOf("arc:prepared_food", "arc:produce")) {
                    PaperContractItems.countMatching(player, key) shouldBe 0
                    PaperContractItems.available(key) shouldBe false
                    PaperContractItems.matchesKey(key, key) shouldBe false
                    PaperContractItems.preview(key) shouldBe null
                    PaperContractItems.material(key) shouldBe null
                }
                PaperContractItems.countMatching(player, PaperContractItems.CUSTOM_HARVEST) shouldBe 0
                PaperContractItems.countMatching(player, "minecraft:wheat") shouldBe 9
                PaperContractItems.countMatching(player, "minecraft:bread") shouldBe 7
                PaperContractItems.previewKey(cookie, PaperContractItems.keyOf(cookie)) shouldBe null
                val changed = cookie.clone().apply { editMeta { it.customName(Component.text("Трофей")) } }
                PaperContractItems.keyOf(changed) shouldBe null
                for (id in listOf("apple_juice", "bread_loaf_copy", "pepper_seed", "plate")) {
                    PaperContractItems.keyOf(crop("food_and_produce:$id")) shouldBe null
                }
                harvestReady(false)
                PaperContractItems.keyOf(cookie) shouldBe null
                PaperContractItems.keyOf(ItemStack(Material.COOKIE)) shouldBe "minecraft:cookie"
            }
        }
    }

    @Test
    fun `only original ItemsAdder produce qualifies and all qualities share one counter`() {
        MockBukkitTestRuntime.open().use { paper ->
            val player = paper.addPlayer("Farmer")
            val plain = ItemStack(Material.APPLE, 7)
            val tomato = crop("customcrops:tomato", 3)
            val blueberry = crop("customcrops:blueberry_golden_star", 4)
            val renamed = blueberry.clone().apply { editMeta { it.customName(Component.text("Другой плод")) } }
            val imitation = blueberry.clone().apply { editMeta { it.persistentDataContainer.remove(testId) } }
            val produce = PaperContractItems.CUSTOM_HARVEST
            PaperContractItems.keyOf(tomato) shouldBe null
            PaperContractItems.keyOf(plain) shouldBe "minecraft:apple"
            withHarvest(paper) {
                harvestReady(false)
                PaperContractItems.keyOf(tomato) shouldBe null
                PaperContractItems.available(produce) shouldBe false
                PaperContractItems.keyOf(plain) shouldBe "minecraft:apple"
                harvestReady(true)
                for (id in listOf("blueberry", "cabbage", "cherry", "chinese_cabbage", "corn", "eggplant",
                    "garlic", "grape", "hop", "pepper", "pineapple", "pitaya", "strawberry", "tomato")) {
                    for (suffix in listOf("", "_silver_star", "_golden_star")) {
                        PaperContractItems.keyOf(crop("customcrops:$id$suffix")) shouldBe produce
                    }
                }
                PaperContractItems.keyOf(crop("customcrops:golden_tomato")) shouldBe produce
                val held = requireNotNull(PaperContractItems.previewKey(blueberry, produce))
                held shouldBe "customcrops:blueberry_golden_star"
                PaperContractItems.preview(held) shouldBe crop(held)
                PaperContractItems.preview("customcrops:watering_can_1") shouldBe null
                PaperContractItems.preview(produce) shouldBe crop("customcrops:tomato")
                blueberry.amount shouldBe 4
                listOf("tomato_seeds", "tomato_stage_1", "tomato_stage_golden", "gigantic_tomato",
                    "blueberry_seeds", "cherry_seeds", "strawberry_seeds", "watering_can_1",
                    "cherry_stage_1", "cherry_star", "gigantic_cherry",
                    "apple", "redpacket", "tomato_star", "Tomato").forEach {
                    PaperContractItems.keyOf(crop("customcrops:$it")) shouldBe null
                }
                PaperContractItems.keyOf(crop("other:tomato")) shouldBe null
                PaperContractItems.keyOf(crop("food_and_produce:strawberry")) shouldBe null
                PaperContractItems.keyOf(imitation) shouldBe null
                PaperContractItems.keyOf(renamed) shouldBe null
                PaperContractItems.keyOf(blueberry.withType(Material.PAPER)) shouldBe null
                listOf(plain, tomato, blueberry, renamed, imitation).forEachIndexed(player.inventory::setItem)
                PaperContractItems.countMatching(player, produce) shouldBe 7
                PaperContractItems.countMatching(player, "minecraft:apple") shouldBe 7
                every { CustomStack.getInstance(any()) } throws NoSuchMethodError("missing model API")
                PaperContractItems.preview(held) shouldBe null
                PaperContractItems.preview(produce) shouldBe null
                every { CustomStack.byItemStack(any()) } throws NoSuchMethodError("incompatible API")
                PaperContractItems.previewKey(blueberry, produce) shouldBe produce
                PaperContractItems.preview("minecraft:coal") shouldBe ItemStack(Material.COAL)
                PaperContractItems.keyOf(tomato) shouldBe null
                PaperContractItems.keyOf(plain) shouldBe "minecraft:apple"
            }
        }
    }

    @Test
    fun `a legacy tray and journal return exact old goods without registering their recipes`() {
        MockBukkitTestRuntime.open().use { paper ->
            val player = paper.addPlayer("Return")
            val meal = crop("food_and_produce:apple_pie", 4).withType(Material.COOKIE)
            val berry = crop("food_and_produce:strawberry", 7)
            val goods = listOf(meal, berry)
            val oldTray = goods + List<ItemStack?>(7) { null }
            player.persistentDataContainer.set(NamespacedKey("arc", "contract_desk_food_orders"),
                PersistentDataType.BYTE_ARRAY, encodeContractDeskItems(oldTray))
            val desk = ContractDeskStorage(player, "food_orders", { PaperContractItems.keyOf(it) != null },
                PaperPlayerDataPersistence {})
            desk.recover()
            player.inventory.storageContents.filterNotNull() shouldBe goods
            desk.snapshot().filterNotNull() shouldBe emptyList()
            for ((key, stack) in listOf("arc:prepared_food" to meal, "arc:produce" to berry)) {
                val old = EscrowedItemPayload.capture(key, stack.amount, stack.serializeAsBytes())
                PaperContractItemPayloadCodec.restore(old) shouldBe stack
            }
        }
    }

    @Test
    fun `desk saves and returns exact quality stacks even when the provider goes offline`() {
        MockBukkitTestRuntime.open().use { paper -> withHarvest(paper) {
            val player = paper.addPlayer("Refund")
            val produce = PaperContractItems.CUSTOM_HARVEST
            val storage = ContractDeskStorage(player, "food_orders", { PaperContractItems.keyOf(it) != null },
                PaperPlayerDataPersistence {})
            val original = storage.snapshot().toMutableList().apply {
                this[0] = ItemStack(Material.APPLE, 9)
                this[1] = crop("customcrops:tomato", 3)
                this[2] = crop("customcrops:grape_silver_star", 4)
            }
            storage.compareAndSet(storage.snapshot(), original) shouldBe true
            storage.pending = true
            mockkObject(ContractOriginGate)
            try {
                every { ContractOriginGate.canSubmit(player, "food_orders") } returns true
                storage.prepare(produce, 8) shouldBe null
                val prepared = requireNotNull(storage.prepare(produce, 5))
                prepared.payloads.map { it.itemKey } shouldBe listOf(produce, produce)
                prepared.payloads.map(PaperContractItemPayloadCodec::restore) shouldBe
                    listOf(original[1], crop("customcrops:grape_silver_star", 2))
                runBlocking { prepared.removeExact() } shouldBe ContractInventoryMutation.Confirmed
                storage.snapshot().take(3) shouldBe listOf(original[0], null, crop("customcrops:grape_silver_star", 2))
                runBlocking { prepared.restoreExact() } shouldBe ContractInventoryMutation.Confirmed
                val retry = requireNotNull(storage.prepare(produce, 5))
                paper.server.pluginManager.disablePlugin(requireNotNull(paper.server.pluginManager.getPlugin("ItemsAdder")))
                runBlocking { retry.removeExact() } shouldBe ContractInventoryMutation.NotPerformed("item_provider_unavailable")
                storage.prepare(produce, 1) shouldBe null
                storage.snapshot() shouldBe original
                storage.pending = false
                storage.returnItems()
                player.inventory.storageContents.filterNotNull() shouldBe original.filterNotNull()
                storage.snapshot().filterNotNull() shouldBe emptyList()
            } finally { unmockkObject(ContractOriginGate) }
        } }
    }

    private fun legacyItem(id: String? = "tuna_fish", size: Float? = 92.5f): ByteArray {
        val catch = CompoundBinaryTag.builder().apply {
            if (id != null) putString("id", id)
            if (size != null) putFloat("size", size)
        }.build()
        val data = CompoundBinaryTag.builder().put(CatchItems.LEGACY_TAG, catch).build()
        val components = CompoundBinaryTag.builder().put("minecraft:custom_data", data).build()
        val root = CompoundBinaryTag.builder().put("components", components).build()
        val bytes = ByteArrayOutputStream()
        BinaryTagIO.writer().write(root, bytes, BinaryTagIO.Compression.GZIP)
        return bytes.toByteArray()
    }

    // MockBukkit drops the model component on ItemMeta copies and has a different binary item format.
    private fun tuna(): ItemStack {
        val metadata = ItemStack(Material.COD).itemMeta.apply {
            itemName(Component.text("Тунец"))
            setCustomModelDataComponent(customModelDataComponent.apply { floats = listOf(50001f) })
        }
        return mockk<ItemStack> {
            every { type } returns Material.COD
            every { amount } returns 1
            every { isSimilar(any()) } returns false
            every { itemMeta } returns metadata
        }
    }

    @Test
    fun `old catches retain their identity without an installed provider or atlas tags`() {
        MockBukkitTestRuntime.open().use {
            val tuna = tuna()
            val plain = ItemStack(Material.COD, 5)
            val player = mockk<Player> { every { inventory.storageContents } returns arrayOf(tuna, plain) }
            val key = PaperContractItems.CUSTOM_CATCH
            PaperContractItems.available(key) shouldBe true
            for (size in listOf(40f, 92.5f, 180f)) {
                every { tuna.serializeAsBytes() } returns legacyItem(size = size)
                PaperContractItems.keyOf(tuna) shouldBe key
            }
            PaperContractItems.previewKey(tuna, key) shouldBe "arc:custom_catch/50001"
            PaperContractItems.preview("arc:custom_catch/123456") shouldBe null
            PaperContractItems.preview("arc:custom_catch/bad") shouldBe null
            PaperContractItems.preview("arc:custom_catch/50001")?.type shouldBe Material.COD
            PaperContractItems.countMatching(player, key) shouldBe 1
            PaperContractItems.countMatching(player, PaperContractItems.ANY_RAW_FISH) shouldBe 5
            PaperContractItems.countMatching(player, "minecraft:cod") shouldBe 5
            val meta = tuna.itemMeta
            meta.customName(Component.text("Тунец"))
            PaperContractItems.keyOf(tuna) shouldBe null
            meta.customName(null)
            meta.itemName(Component.text("Щука"))
            PaperContractItems.keyOf(tuna) shouldBe null
            meta.itemName(Component.text("Тунец"))
            for (value in listOf(null, 39.9f, 180.1f, Float.NaN, Float.POSITIVE_INFINITY)) {
                every { tuna.serializeAsBytes() } returns legacyItem(size = value)
                PaperContractItems.keyOf(tuna) shouldBe null
            }
            for (id in listOf(null, "cod", "pike_fish", "other:tuna_fish")) {
                every { tuna.serializeAsBytes() } returns legacyItem(id = id)
                PaperContractItems.keyOf(tuna) shouldBe null
            }
            every { tuna.serializeAsBytes() } returns byteArrayOf(1, 2, 3)
            PaperContractItems.keyOf(tuna) shouldBe null
            PaperContractItems.countMatching(player, key) shouldBe 0
            PaperContractItems.countMatching(player, PaperContractItems.ANY_RAW_FISH) shouldBe 5
        }
    }

    @Test
    fun `only Spawn marks a new catch for sale and no display metadata can replace a missing mark`() {
        MockBukkitTestRuntime.open().use {
            val tuna = tuna()
            val meta = tuna.itemMeta
            val tags = meta.persistentDataContainer
            val spawn = NamespacedKey("arcfishing", "spawn")
            val version = NamespacedKey("arcfishing", "version")
            val species = NamespacedKey("arcfishing", "species")
            val length = NamespacedKey("arcfishing", "length_mm")
            val key = PaperContractItems.CUSTOM_CATCH
            every { tuna.serializeAsBytes() } returns legacyItem(null, null)
            PaperContractItems.keyOf(tuna) shouldBe null // decoration
            tags.set(species, PersistentDataType.STRING, "tuna_fish")
            tags.set(version, PersistentDataType.INTEGER, 1)
            tags.set(length, PersistentDataType.INTEGER, 925)
            PaperContractItems.keyOf(tuna) shouldBe null // Survival trophy
            every { tuna.serializeAsBytes() } returns legacyItem()
            PaperContractItems.keyOf(tuna) shouldBe key // old Spawn catch with atlas tags
            tags.set(spawn, PersistentDataType.STRING, "1")
            PaperContractItems.keyOf(tuna) shouldBe null
            tags.set(spawn, PersistentDataType.BYTE, 0)
            PaperContractItems.keyOf(tuna) shouldBe null
            every { tuna.serializeAsBytes() } throws AssertionError("New catches use persistent data")
            tags.set(spawn, PersistentDataType.BYTE, 1)
            val bound = NamespacedKey("elitemobs", "soulbind")
            tags.set(bound, PersistentDataType.INTEGER, 1)
            PaperContractItems.keyOf(tuna) shouldBe null
            tags.remove(bound)
            for (mm in listOf(400, 925, 1800)) {
                tags.set(length, PersistentDataType.INTEGER, mm)
                PaperContractItems.keyOf(tuna) shouldBe key
            }
            for (mm in listOf(399, 1801)) {
                tags.set(length, PersistentDataType.INTEGER, mm)
                PaperContractItems.keyOf(tuna) shouldBe null
            }
            tags.set(length, PersistentDataType.INTEGER, 925)
            tags.set(species, PersistentDataType.STRING, "skoren")
            PaperContractItems.keyOf(tuna) shouldBe null
            tags.set(species, PersistentDataType.STRING, "tuna_fish")
            tags.set(version, PersistentDataType.INTEGER, 2)
            PaperContractItems.keyOf(tuna) shouldBe null
            tags.set(version, PersistentDataType.INTEGER, 1)
            meta.setCustomModelDataComponent(meta.customModelDataComponent.apply { floats = listOf(50002f) })
            PaperContractItems.keyOf(tuna) shouldBe null
        }
    }
}
