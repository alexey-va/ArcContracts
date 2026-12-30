package ru.arc.contracts

import io.kotest.matchers.shouldBe
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.Test
import ru.arc.paper.testing.MockBukkitTestRuntime

class ContractOfferAllocationTest {
    private val now = 2L * ContractMarketPricing.WEEK_MILLIS / 7
    private val gold = "minecraft:gold_ingot"
    private val oak = "minecraft:oak_log"
    private val birch = "minecraft:birch_log"

    @Test
    fun `mixed sale and quick fill at both buyers leave retired food in the bag`() {
        MockBukkitTestRuntime.open().use { paper -> withHarvest(paper) {
            val food = listOf(
                order("food_prepared_food", "arc:prepared_food", 64, 300),
                order("food_produce", "arc:produce", 64, 100),
                order("harvest", PaperContractItems.CUSTOM_HARVEST, 64, 250),
                order("bread", "minecraft:bread", 64, 125),
            ).map { it.copy(contract = it.contract.copy(group = "food_orders")) }
            val orders = food + order("guild", "minecraft:wheat", 64, 90)
            val old = listOf(crop("food_and_produce:bread_loaf", 4).withType(Material.BREAD),
                crop("food_and_produce:strawberry", 3), crop("food_and_produce:new_flour", 8).withType(Material.WHEAT))
            val good = listOf(crop("customcrops:strawberry", 2), ItemStack(Material.BREAD, 5), ItemStack(Material.WHEAT, 7))
            val mixed = old + good
            val tray = List<ItemStack?>(4) { null }
            broughtOrders(mixed, orders) shouldBe setOf("harvest", "bread", "guild")
            val offers = ContractOfferPlanner.plan(mixed, orders, now)
            offers.associate { it.view.contract.id to it.quantity } shouldBe mapOf("harvest" to 2, "bread" to 5, "guild" to 7)
            offers.sumOf { it.payoutMinor } shouldBe 1_755L
            for (group in listOf("food_orders", "guild_orders")) {
                contractDeskFill(tray, old, orders, group, now).moved shouldBe 0
                val filled = contractDeskFill(tray, mixed, orders, group, now)
                filled.moved shouldBe 7
                filled.inventory.take(old.size) shouldBe old
                filled.tray.filterNotNull() shouldBe if (group == "food_orders") good.take(2) else good.takeLast(1)
            }
        } }
    }

    @Test
    fun `one fewer ingot at the forge leaves a full minimum for the bank`() {
        MockBukkitTestRuntime.open().use {
            val forge = order("forge", gold, 128, 1125, target = 667, dynamic = true)
            val bank = order("bank", gold, 300, 1125, minimum = 16, maximum = 128,
                target = 1500, supplied = 100, dynamic = true)
            val full = List(2) { ItemStack(Material.GOLD_INGOT, 64) }
            val items = full + ItemStack(Material.GOLD_INGOT, 15)
            ContractOfferPlanner.plan(full, listOf(forge), now).single().payoutMinor shouldBe 143_940L
            ContractOfferPlanner.plan(full, listOf(bank), now).single().payoutMinor shouldBe 142_448L
            for (orders in listOf(listOf(forge, bank), listOf(bank, forge))) {
                val offers = ContractOfferPlanner.plan(items, orders, now)
                offers.map { it.view.contract.id to it.quantity } shouldBe listOf("forge" to 127, "bank" to 16)
                offers.map { it.payoutMinor } shouldBe listOf(142_896L, 18_310L)
                offers.sumOf { it.payoutMinor } shouldBe 161_206L
                val tray = List<ItemStack?>(3) { null }
                val filled = contractDeskFill(tray, items, orders, forge.contract.group, now)
                filled.moved shouldBe 127
                filled.inventory.filterNotNull().sumOf { it.amount } shouldBe 16
                for (offer in offers) {
                    val group = offer.view.contract.group
                    val first = contractDeskFill(tray, items, orders, group, now)
                    first.moved shouldBe offer.quantity
                    val second = contractDeskFill(first.tray, first.inventory, orders, group, now)
                    second.moved shouldBe 0
                    second.tray shouldBe first.tray
                    second.inventory shouldBe first.inventory
                }
                val single = listOf(ItemStack(Material.GOLD_INGOT, 16))
                contractDeskFill(tray, single, orders, bank.contract.group, now).moved shouldBe 16
                val limited = orders.map { it.copy(weeklyBudgetMinor = 161_205) }
                ContractOfferPlanner.plan(items, limited, now).single().quantity shouldBe 128
            }
            items.map { it.amount } shouldBe listOf(64, 64, 15)
        }
    }

    @Test
    fun `a bank visit for ink leaves the gold recommended for another buyer untouched`() {
        MockBukkitTestRuntime.open().use {
            val forge = order("forge", gold, 128, 120)
            val bank = order("bank", gold, 300, 100, minimum = 16)
            val ink = order("ink", "minecraft:ink_sac", 64, 80).let {
                it.copy(contract = it.contract.copy(group = bank.contract.group))
            }
            val orders = listOf(forge, bank, ink)
            val goldStack = ItemStack(Material.GOLD_INGOT, 16)
            val inkStack = ItemStack(Material.INK_SAC, 32)
            val tray = List<ItemStack?>(3) { null }
            for (items in listOf(listOf(goldStack, inkStack), listOf(inkStack, goldStack))) {
                val filled = contractDeskFill(tray, items, orders, bank.contract.group, now)
                filled.tray.filterNotNull() shouldBe listOf(inkStack)
                filled.inventory.filterNotNull() shouldBe listOf(goldStack)
                contractDeskFill(filled.tray, filled.inventory, orders, bank.contract.group, now).moved shouldBe 0
            }
        }
    }

    @Test
    fun `only split an unsellable tail when the pair pays more and both orders can accept it`() {
        MockBukkitTestRuntime.open().use {
            val forge = order("forge", gold, 128, 100)
            val bank = order("bank", gold, 128, 90, minimum = 16)
            val items = List(2) { ItemStack(Material.GOLD_INGOT, 64) } + ItemStack(Material.GOLD_INGOT, 15)
            fun plan(first: ResourceContractPlayerView, second: ResourceContractPlayerView) =
                ContractOfferPlanner.plan(items, listOf(first, second), now).map { it.view.contract.id to it.quantity }
            // Never let the higher unit price reclaim the single ingot reserved for the second batch.
            plan(forge, bank) shouldBe listOf("forge" to 127, "bank" to 16)
            plan(forge, bank.copy(playerPayoutMinorPerUnit = 5)) shouldBe listOf("forge" to 128)
            plan(forge, bank.copy(playerRemainingQuantity = 15)) shouldBe listOf("forge" to 128)
            plan(forge, bank.copy(minSubmissionQuantity = 15)) shouldBe listOf("forge" to 128, "bank" to 15)
            plan(order("forge", gold, 160, 100, maximum = 128), bank) shouldBe listOf("forge" to 143)
        }
    }

    @Test
    fun `family batches consume birch before oak required by the guild regardless of slot order`() {
        MockBukkitTestRuntime.open().use {
            val workshop = order("workshop", ContractItemFamilies.LOGS, 32, 125, maximum = 12)
            val guild = order("guild", oak, 32, 100, minimum = 32)
            val items = listOf(ItemStack(Material.OAK_LOG, 32), ItemStack(Material.BIRCH_LOG, 32))
            for (stacks in listOf(items, items.reversed())) {
                val offers = ContractOfferPlanner.plan(stacks, listOf(workshop, guild), now)
                offers.map { it.view.contract.id to it.quantity } shouldBe listOf("workshop" to 32, "guild" to 32)
                offers.first().items shouldBe mapOf(birch to 32)
                offers.last().items shouldBe emptyMap()
                offers.sumOf { it.payoutMinor } shouldBe 7_200L
                val tray = List<ItemStack?>(3) { null }
                val filled = contractDeskFill(tray, stacks, listOf(workshop, guild), workshop.contract.group, now)
                filled.tray.filterNotNull() shouldBe listOf(ItemStack(Material.BIRCH_LOG, 32))
                filled.inventory.filterNotNull() shouldBe listOf(ItemStack(Material.OAK_LOG, 32))
            }
            val staged = listOf(ItemStack(Material.OAK_LOG, 10), null, null)
            val remaining = listOf(ItemStack(Material.OAK_LOG, 22), ItemStack(Material.BIRCH_LOG, 32))
            val manual = contractDeskFill(staged, remaining, listOf(workshop, guild), workshop.contract.group, now)
            manual.tray.filterNotNull() shouldBe listOf(ItemStack(Material.OAK_LOG, 10), ItemStack(Material.BIRCH_LOG, 22))
            manual.moved shouldBe 22
            // At a single desk there is no competing buyer. Preserve the native first-slot order.
            ContractOfferPlanner.plan(items, listOf(workshop), now).single().items shouldBe mapOf(oak to 32)
        }
    }

    @Test
    fun `a family may use only the surplus of a shared material when both species have buyers`() {
        MockBukkitTestRuntime.open().use {
            val workshop = order("workshop", ContractItemFamilies.LOGS, 32, 125)
            val orders = listOf(workshop, order("oak", oak, 32, 100, minimum = 32),
                order("birch", birch, 32, 100, minimum = 32))
            val items = listOf(ItemStack(Material.OAK_LOG, 32), ItemStack(Material.BIRCH_LOG, 64))
            val offers = ContractOfferPlanner.plan(items, orders, now)
            offers.first().items shouldBe mapOf(birch to 32)
            offers.sumOf { it.quantity } shouldBe 96
        }
    }

    @Test
    fun `filling a later desk twice cannot take the budget allocated to another buyer`() {
        MockBukkitTestRuntime.open().use {
            val guild = order("guild", oak, 64, 100).copy(weeklyBudgetMinor = 3_300)
            val food = order("food", "minecraft:potato", 64, 100).copy(weeklyBudgetMinor = 3_300)
            val orders = listOf(guild, food)
            val items = listOf(ItemStack(Material.OAK_LOG, 32), ItemStack(Material.POTATO, 64))
            for (inventory in listOf(items, items.reversed())) {
                val tray = List<ItemStack?>(3) { null }
                fun fill(before: List<ItemStack?>, bag: List<ItemStack?>) =
                    contractDeskFill(before, bag, orders, food.contract.group, now)
                val first = fill(tray, inventory)
                first.moved shouldBe 1
                val again = fill(first.tray, first.inventory)
                again.moved shouldBe 0
                again.tray shouldBe first.tray
                again.inventory shouldBe first.inventory
            }
        }
    }

    @Test
    fun `bulk fill keeps the same fish allocation as the book when a shared order pays more`() {
        MockBukkitTestRuntime.open().use {
            val orders = fishOrders()
            val items = listOf(ItemStack(Material.COD, 39), ItemStack(Material.SALMON, 64), ItemStack(Material.SALMON, 29))
            val tray = List<ItemStack?>(4) { null }
            for (inventory in listOf(items, items.reversed())) {
                val book = ContractOfferPlanner.plan(inventory, orders, now, catalogOrder = true)
                val first = contractDeskFill(tray, inventory, orders, "food_orders", now)
                first.moved shouldBe book.sumOf { it.quantity }
                ContractOfferPlanner.plan(first.tray, orders, now) shouldBe book
                contractDeskFill(first.tray, first.inventory, orders, "food_orders", now).moved shouldBe 0
            }
        }
    }

    @Test
    fun `a gap before manually staged cod must not change the first species on Escape`() {
        MockBukkitTestRuntime.open().use {
            val orders = fishOrders()
            val tray = listOf(null, ItemStack(Material.COD, 39), null)
            val bag = listOf(ItemStack(Material.SALMON, 64), ItemStack(Material.SALMON, 29))
            val offers = ContractOfferPlanner.plan(tray + bag, orders, now)
            val first = contractDeskFill(tray, bag, orders, "food_orders", now)
            first.moved shouldBe 89
            ContractOfferPlanner.plan(first.tray, orders, now) shouldBe offers
            contractDeskFill(first.tray, first.inventory, orders, "food_orders", now).moved shouldBe 0
        }
    }

    @Test
    fun `a manually staged golden apple keeps the last coins even when bread comes first in the catalog`() {
        MockBukkitTestRuntime.open().use {
            val bread = order("bread", "minecraft:bread", 64, 500)
            val apple = order("apple", "minecraft:golden_apple", 1, 6000)
            val food = listOf(bread, apple).map { it.copy(contract = it.contract.copy(group = "food_orders")) }
            val orders = (food + order("guild", oak, 64, 100)).map { it.copy(weeklyBudgetMinor = 6000) }
            val tray = listOf(null, ItemStack(Material.GOLDEN_APPLE), null)
            val inventory = listOf(ItemStack(Material.BREAD, 12))
            val fill = contractDeskFill(tray, inventory, orders, "food_orders", now)
            fill.moved shouldBe 0
            fill.tray shouldBe tray
            fill.inventory shouldBe inventory
        }
    }

    @Test
    fun `a premium species keeps the last slot and its excess does not change the shared quote`() {
        MockBukkitTestRuntime.open().use {
            val orders = fishOrders()
            val inventory = listOf(ItemStack(Material.COD, 55), ItemStack(Material.TROPICAL_FISH, 64),
                ItemStack(Material.TROPICAL_FISH, 15))
            val one = contractDeskFill(listOf(null), inventory, orders, "food_orders", now)
            one.tray shouldBe listOf(inventory[1])
            one.inventory shouldBe listOf(inventory[0], null, inventory[2])
            val filled = contractDeskFill(List(4) { null }, inventory, orders, "food_orders", now)
            ContractOfferPlanner.plan(filled.tray, orders, now) shouldBe
                ContractOfferPlanner.plan(inventory, orders, now, catalogOrder = true)
            contractDeskFill(filled.tray, filled.inventory, orders, "food_orders", now).moved shouldBe 0
        }
    }

    @Test
    fun `one empty bank slot goes to ink when eight separate books cannot fit`() {
        MockBukkitTestRuntime.open().use {
            val orders = listOf(
                order("gold", gold, 300, 1125, minimum = 16),
                order("books", "minecraft:writable_book", 100, 3000, minimum = 8),
                order("ink", "minecraft:ink_sac", 400, 375, minimum = 32),
            ).map { it.copy(contract = it.contract.copy(group = "bank_orders")) }
            val books = List(8) { ItemStack(Material.WRITABLE_BOOK) }
            val ink = ItemStack(Material.INK_SAC, 32)
            val tray = List(23) { ItemStack(Material.GOLD_INGOT) } + listOf(null)
            val fill = contractDeskFill(tray, books + ink, orders, "bank_orders", now)
            fill.moved shouldBe 32
            fill.tray shouldBe tray.dropLast(1) + ink
            fill.inventory shouldBe books + listOf(null)
            val enough = contractDeskFill(List(8) { null }, books + ink, orders, "bank_orders", now)
            enough.tray shouldBe books
            enough.inventory.filterNotNull() shouldBe listOf(ink)
        }
    }

    @Test
    fun `a golden tomato is manual even though its base item is an ordinary apple`() {
        MockBukkitTestRuntime.open().use { paper ->
            withHarvest(paper) {
                val produce = order("food", PaperContractItems.CUSTOM_HARVEST, 10, 250)
                val orders = listOf(produce)
                val rare = crop("customcrops:golden_tomato", 2)
                val ordinary = crop("customcrops:tomato", 3)
                val quality = crop("customcrops:tomato_golden_star", 4)
                val inventory = listOf(ordinary, rare, quality)
                val first = contractDeskFill(List(4) { null }, inventory, orders, "food_orders", now)
                first.moved shouldBe 7
                first.inventory.filterNotNull() shouldBe listOf(rare)
                first.tray.filterNotNull() shouldBe listOf(ordinary, quality)
                val manual = contractDeskFill(listOf(rare, null, null), listOf(ordinary, quality), orders, "food_orders", now)
                ContractOfferPlanner.plan(manual.tray, orders, now).single().quantity shouldBe 9
            }
        }
    }

    private fun fishOrders() = listOf(
        order("catch", PaperContractItems.ANY_RAW_FISH, 64, 125),
        order("cod", "minecraft:cod", 64, 100),
        order("salmon", "minecraft:salmon", 64, 100),
        order("tropical", "minecraft:tropical_fish", 64, 300),
    ).map { it.copy(contract = it.contract.copy(group = "food_orders")) }

    private fun order(
        id: String, key: String, cap: Long, price: Long,
        minimum: Int = 1, maximum: Int = cap.toInt(), target: Long = 10_000, supplied: Long = 0, dynamic: Boolean = false,
    ): ResourceContractPlayerView {
        val definition = ResourceContractDefinition(
            id, id, key, ContractFunding.SERVER_ENVELOPE, 0, ContractMarketPricing.WEEK_MILLIS,
            price, 1_000_000, target, cap, minimum, maximum, group = "${id}_orders", dynamicPricing = dynamic,
        )
        val unit = ContractMarketPricing.unitPayoutMinor(definition, supplied, now)
        val view = ResourceContractView(
            id, id, key, definition.funding.label, ContractStatus.OPEN.label, 0, definition.windowEndsAt,
            unit, definition.budgetMinor, spentMinor = supplied * price, reservedMinor = 0,
            targetQuantity = target, acceptedQuantity = supplied, reservedQuantity = 0,
            remainingQuantity = target - supplied, contributors = if (supplied == 0L) 0 else 1,
            group = definition.group, basePayoutMinorPerUnit = price, minSubmissionQuantity = minimum,
        )
        return ResourceContractPlayerView(
            view, minimum, maximum, cap, playerAcceptedQuantity = 0, playerReservedQuantity = 0,
            playerRemainingQuantity = cap, playerPayoutMinorPerUnit = unit, capBasisPoints = 10_000,
            payoutBasisPoints = 10_000, pricingDefinition = definition.takeIf { dynamic },
            pricingSupply = supplied, pricingAt = now,
        )
    }
}
