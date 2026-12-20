package ru.arc.contracts

import dev.lone.itemsadder.api.CustomStack
import dev.lone.itemsadder.api.ItemsAdder
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import net.momirealms.customfishing.api.BukkitCustomFishingPlugin
import org.bukkit.Bukkit
import org.bukkit.inventory.ItemStack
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

    fun accepts(item: ItemStack, check: (ItemStack) -> Boolean) = read { check(item) } == true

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
    // ItemsAdder 4.0.18 exposes this flag before the registry exists. The 3.x API marks it deprecated.
    @Suppress("DEPRECATION")
    fun ready() = ItemsAdder.areItemsLoaded()

    fun preview(id: String = "customcrops:tomato"): ItemStack? =
        if (id in ids) CustomStack.getInstance(id)?.itemStack?.asOne() else null

    fun model(stack: ItemStack): String? = CustomStack.byItemStack(stack)?.namespacedID?.takeIf { it in ids }

    private val ids = buildSet {
        for (crop in listOf("blueberry", "cabbage", "cherry", "chinese_cabbage", "corn", "eggplant",
            "garlic", "grape", "hop", "pepper", "pineapple", "pitaya", "strawberry", "tomato")) {
            add("customcrops:$crop")
            add("customcrops:${crop}_silver_star")
            add("customcrops:${crop}_golden_star")
        }
        add("customcrops:golden_tomato")
    }

    fun accepts(stack: ItemStack): Boolean {
        val id = CustomStack.byItemStack(stack)?.namespacedID ?: return false
        if (id !in ids) return false
        // CustomCrops drops a clone of the registered item. Compare all metadata, ignoring only quantity.
        return stack.isSimilar(CustomStack.getInstance(id)?.itemStack ?: return false)
    }
}

internal object CatchItems {
    // CustomFishing/contents/item/default.yml. The size is stored in centimetres.
    private data class Species(val model: Int, val sizes: ClosedFloatingPointRange<Float>)
    private val species = mapOf(
        "tuna_fish" to Species(50001, 40f..180f),
        "pike_fish" to Species(50004, 25f..140f),
        "gold_fish" to Species(50007, 3f..25f),
        "perch_fish" to Species(50010, 10f..50f),
        "mullet_fish" to Species(50013, 20f..70f),
        "sardine_fish" to Species(50016, 8f..25f),
        "carp_fish" to Species(50019, 20f..100f),
        "cat_fish" to Species(50022, 30f..250f),
        "octopus" to Species(50025, 10f..150f),
        "sunfish" to Species(50028, 40f..240f),
        "red_snapper_fish" to Species(50031, 15f..95f),
        "salmon_void_fish" to Species(50034, 25f..110f),
        "woodskip_fish" to Species(50037, 10f..45f),
        "sturgeon_fish" to Species(50040, 50f..220f),
        "blue_jellyfish" to Species(50043, 2f..35f),
        "pink_jellyfish" to Species(50046, 3f..45f),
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
        val plugin = BukkitCustomFishingPlugin.getInstance()
        val manager = plugin.itemManager
        val id = manager.getCustomFishingItemID(stack) ?: return false
        val expected = species[id] ?: return false
        if (meta.customModelDataComponent.floats.singleOrNull() != expected.model.toFloat()) return false
        val size = manager.getFishSize(stack) ?: return false
        if (size !in expected.sizes) return false
        val name = plugin.lootManager.getLoot(id).orElse(null)?.nick() ?: return false
        return PlainTextComponentSerializer.plainText().serialize(meta.itemName()) == name
    }
}
