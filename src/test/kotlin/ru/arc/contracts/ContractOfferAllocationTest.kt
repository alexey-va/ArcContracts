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
                val split = deskFillOffers(tray, items, orders, forge.contract.group, now)
                val filled = contractQuickFill(tray, items, split)
                filled.moved shouldBe 127
                filled.inventory.filterNotNull().sumOf { it.amount } shouldBe 16
                for (offer in offers) {
                    val group = offer.view.contract.group
                    val first = contractQuickFill(tray, items, deskFillOffers(tray, items, orders, group, now))
                    first.moved shouldBe offer.quantity
                    val second = contractQuickFill(first.tray, first.inventory,
                        deskFillOffers(first.tray, first.inventory, orders, group, now))
                    second.moved shouldBe 0
                    second.tray shouldBe first.tray
                    second.inventory shouldBe first.inventory
                }
                val single = listOf(ItemStack(Material.GOLD_INGOT, 16))
                deskFillOffers(tray, single, orders, bank.contract.group, now).single().quantity shouldBe 16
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
                val offers = deskFillOffers(tray, items, orders, bank.contract.group, now)
                val filled = contractQuickFill(tray, items, offers)
                filled.tray.filterNotNull() shouldBe listOf(inkStack)
                filled.inventory.filterNotNull() shouldBe listOf(goldStack)
                val again = deskFillOffers(filled.tray, filled.inventory, orders, bank.contract.group, now)
                contractQuickFill(filled.tray, filled.inventory, again).moved shouldBe 0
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
                val split = deskFillOffers(tray, stacks, listOf(workshop, guild), workshop.contract.group, now)
                val filled = contractQuickFill(tray, stacks, split)
                filled.tray.filterNotNull() shouldBe listOf(ItemStack(Material.BIRCH_LOG, 32))
                filled.inventory.filterNotNull() shouldBe listOf(ItemStack(Material.OAK_LOG, 32))
            }
            val staged = listOf(ItemStack(Material.OAK_LOG, 10), null, null)
            val remaining = listOf(ItemStack(Material.OAK_LOG, 22), ItemStack(Material.BIRCH_LOG, 32))
            val plan = deskFillOffers(staged, remaining, listOf(workshop, guild), workshop.contract.group, now)
            val manual = contractQuickFill(staged, remaining, plan)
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
