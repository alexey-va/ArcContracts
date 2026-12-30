package ru.arc.contracts

/** Exact vanilla ids, shared by inventory quotes, physical desks and escrow. No suffix matching on custom items. */
internal object ContractItemFamilies {
    const val LOGS = "arc:any_log"
    const val PLANKS = "arc:any_planks"
    const val WOOL = "arc:any_wool"
    private val trees = listOf("oak", "spruce", "birch", "jungle", "acacia", "dark_oak",
        "mangrove", "cherry", "pale_oak", "poplar")
    private val fungi = listOf("crimson", "warped")
    private val colors = listOf("white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray",
        "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black")
    private val families = mapOf(
        PaperContractItems.ANY_RAW_FISH to PaperContractItems.rawFishKeys,
        LOGS to buildSet {
            for (prefix in listOf("", "stripped_")) {
                for (tree in trees) {
                    add("minecraft:$prefix${tree}_log")
                    add("minecraft:$prefix${tree}_wood")
                }
                for (fungus in fungi) {
                    add("minecraft:$prefix${fungus}_stem")
                    add("minecraft:$prefix${fungus}_hyphae")
                }
                add("minecraft:${prefix}bamboo_block")
            }
        },
        PLANKS to (trees + fungi + "bamboo").mapTo(linkedSetOf()) { "minecraft:${it}_planks" },
        WOOL to colors.mapTo(linkedSetOf()) { "minecraft:${it}_wool" },
    )
    private val byMaterial = buildMap {
        for ((key, members) in families) for (member in members) check(put(member, key) == null)
    }

    fun members(order: String): Set<String>? = families[order]
    fun family(material: String): String? = byMaterial[material]
}
