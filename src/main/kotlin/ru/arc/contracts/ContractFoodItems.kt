package ru.arc.contracts

import dev.lone.itemsadder.api.CustomStack
import dev.lone.itemsadder.api.ItemsAdder
import net.kyori.adventure.nbt.BinaryTagIO
import net.kyori.adventure.nbt.NumberBinaryTag
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.NamespacedKey
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import java.io.IOException
import java.util.logging.Level

/** Resolve only installed providers. The always-loaded menu and inventory code uses Paper types only. */
internal class ContractFoodProvider(
    private val plugin: String,
    private val apiClass: String,
    private val ready: () -> Boolean = { true },
) {
    private val present by lazy { runCatching { Class.forName(apiClass, false, javaClass.classLoader) }.isSuccess }
    private var warned = false

    fun available() = Bukkit.getPluginManager().isPluginEnabled(plugin) && present && guarded(ready) == true

    fun <T> read(lookup: () -> T): T? = if (available()) guarded(lookup) else null

    private inline fun <T> guarded(check: () -> T): T? = try {
        check()
    } catch (failure: Throwable) {
        if (failure !is RuntimeException && failure !is LinkageError) throw failure
        if (!warned) {
            warned = true
            Bukkit.getLogger().log(Level.WARNING, "[ArcContracts] Cannot verify $plugin food items", failure)
        }
        null
    }
}

internal object HarvestItems {
    const val GOLDEN_TOMATO = "customcrops:golden_tomato"

    // ItemsAdder 4.0.18 exposes this flag before the registry exists. The 3.x API marks it deprecated.
    @Suppress("DEPRECATION")
    fun ready() = ItemsAdder.areItemsLoaded()

    fun preview(id: String = "customcrops:tomato"): ItemStack? =
        if (id in ids || ContractKitchen.group(id) != null) CustomStack.getInstance(id)?.itemStack?.asOne() else null

    fun model(stack: ItemStack): String? = CustomStack.byItemStack(stack)?.namespacedID?.takeIf { it in ids || ContractKitchen.group(it) != null }

    private val ids = buildSet {
        for (crop in listOf("blueberry", "cabbage", "cherry", "chinese_cabbage", "corn", "eggplant",
            "garlic", "grape", "hop", "pepper", "pineapple", "pitaya", "strawberry", "tomato")) {
            add("customcrops:$crop")
            add("customcrops:${crop}_silver_star")
            add("customcrops:${crop}_golden_star")
        }
        add(GOLDEN_TOMATO)
    }

    fun order(stack: ItemStack): String? {
        val id = model(stack) ?: return null
        val order = if (id in ids) PaperContractItems.CUSTOM_HARVEST else ContractKitchen.group(id) ?: return null
        // Match every component against the installed prototype, ignoring only the stack size.
        return order.takeIf { stack.isSimilar(CustomStack.getInstance(id)?.itemStack ?: return null) }
    }
}

internal object CatchItems {
    private val spawn = NamespacedKey("arcfishing", "spawn")
    private val version = NamespacedKey("arcfishing", "version")
    private val speciesId = NamespacedKey("arcfishing", "species")
    private val length = NamespacedKey("arcfishing", "length_mm")
    private val fishingKeys = setOf(spawn, version, speciesId, length)
    private val reader = BinaryTagIO.reader(262_144L)
    const val LEGACY_TAG = "CustomFishing"

    private data class Species(val name: String, val model: Int, val sizes: ClosedFloatingPointRange<Float>)
    private val species = mapOf(
        "tuna_fish" to Species("Тунец", 50001, 40f..180f),
        "pike_fish" to Species("Щука", 50004, 25f..140f),
        "gold_fish" to Species("Золотая рыбка", 50007, 3f..25f),
        "perch_fish" to Species("Окунь", 50010, 10f..50f),
        "mullet_fish" to Species("Кефаль", 50013, 20f..70f),
        "sardine_fish" to Species("Сардина", 50016, 8f..25f),
        "carp_fish" to Species("Карп", 50019, 20f..100f),
        "cat_fish" to Species("Сом", 50022, 30f..250f),
        "octopus" to Species("Осьминог", 50025, 10f..150f),
        "sunfish" to Species("Рыба-луна", 50028, 40f..240f),
        "red_snapper_fish" to Species("Красный луциан", 50031, 15f..95f),
        "salmon_void_fish" to Species("Лосось Пустоты", 50034, 25f..110f),
        "woodskip_fish" to Species("Древолаз", 50037, 10f..45f),
        "sturgeon_fish" to Species("Осётр", 50040, 50f..220f),
        "blue_jellyfish" to Species("Синяя медуза", 50043, 2f..35f),
        "pink_jellyfish" to Species("Розовая медуза", 50046, 3f..45f),
    )

    /** A display model only. No fishing identity, generated size or reward data. */
    fun preview(model: Int = species.getValue("tuna_fish").model): ItemStack? {
        if (species.values.none { it.model == model }) return null
        return ItemStack(org.bukkit.Material.COD).apply {
            editMeta { meta ->
                meta.setCustomModelDataComponent(meta.customModelDataComponent.apply {
                    floats = listOf(model.toFloat())
                })
            }
        }
    }

    fun model(stack: ItemStack): Int? =
        stack.itemMeta.customModelDataComponent.floats.singleOrNull()?.toInt()

    fun accepts(stack: ItemStack): Boolean {
        val meta = stack.itemMeta
        if (meta.hasCustomName() || !meta.hasItemName() || meta.hasEnchants()) return false
        val model = meta.customModelDataComponent.floats.singleOrNull() ?: return false
        val (id, fish) = species.entries.firstOrNull { it.value.model.toFloat() == model } ?: return false
        if (PlainTextComponentSerializer.plainText().serialize(meta.itemName()) != fish.name) return false
        val tags = meta.persistentDataContainer
        // An owner lock, seasonal trophy or another plugin's marker must survive a bulk fill.
        if (tags.keys.any { it !in fishingKeys }) return false
        if (!tags.has(spawn)) return legacyCatch(stack, id, fish)
        // The three display fields also exist on Survival trophies. Only Spawn marks a catch for sale.
        return tags.has(spawn, PersistentDataType.BYTE) && tags.get(spawn, PersistentDataType.BYTE) == 1.toByte() &&
            tags.has(version, PersistentDataType.INTEGER) && tags.get(version, PersistentDataType.INTEGER) == 1 &&
            tags.has(speciesId, PersistentDataType.STRING) && tags.get(speciesId, PersistentDataType.STRING) == id &&
            tags.has(length, PersistentDataType.INTEGER) &&
            tags.get(length, PersistentDataType.INTEGER)?.let { it / 10f in fish.sizes } == true
    }

    // Older catches have an immutable compound outside Bukkit's persistent data container.
    private fun legacyCatch(stack: ItemStack, id: String, fish: Species): Boolean {
        return try {
            val item = reader.read(stack.serializeAsBytes().inputStream(), BinaryTagIO.Compression.GZIP)
            val data = item.getCompound("components").getCompound("minecraft:custom_data").getCompound(LEGACY_TAG)
            val size = (data.get("size") as? NumberBinaryTag)?.floatValue() ?: return false
            data.getString("id") == id && size in fish.sizes
        } catch (_: IOException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
