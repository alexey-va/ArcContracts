package ru.arc.contracts

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ContractDeskOfferTest {
    private val order = ResourceContractDefinition(
        "raw_iron", "Железо", "minecraft:raw_iron", ContractFunding.SERVER_ENVELOPE,
        windowStartsAt = 1_000, windowEndsAt = 1_000 + ContractMarketPricing.WEEK_MILLIS,
        payoutMinorPerUnit = 25L, budgetMinor = 25_000, targetQuantity = 1000, perPlayerQuantityCap = 10,
        minSubmissionQuantity = 2, maxSubmissionQuantity = 8, group = "forge_orders",
    )

    private fun offer(
        definition: ResourceContractDefinition = order,
        state: ResourceContractState = ResourceContractState.empty(definition),
        pending: List<ContractQuotaReservation> = emptyList(),
        weekly: Long = Long.MAX_VALUE,
        now: Long = 1_500,
    ): ContractDeskOffer? {
        val reserved = pending.sumOf { it.quantity }
        val view = ResourceContractView(
            definition.id, definition.displayName, definition.itemKey, definition.funding.label, state.status.label,
            definition.windowStartsAt, definition.windowEndsAt, definition.payoutMinorPerUnit, definition.budgetMinor,
            state.spentMinor, pending.sumOf { it.payoutMinor }, definition.targetQuantity,
            state.acceptedQuantity, reserved, definition.targetQuantity - state.acceptedQuantity - reserved,
            (state.perPlayerQuantity.keys + pending.map { it.playerId }).size, definition.group,
        )
        return deskOffer(definition, state, view,
            pending.groupingBy { it.playerId }.fold(0L) { total, hold -> total + hold.quantity }, weekly, now)
    }

    @Test
    fun `only open orders that can cover a minimum batch make an offer`() {
        val raw = ResourceContractState.empty(order)
        for (status in ContractStatus.entries.filterNot { it == ContractStatus.OPEN }) {
            offer(state = raw.copy(status = status)) shouldBe null
        }
        offer(now = 999) shouldBe null
        offer(now = order.windowEndsAt) shouldBe null
        offer(weekly = 49) shouldBe null
        offer(definition = order.copy(targetQuantity = 2),
            pending = listOf(ContractQuotaReservation("pending", "other", 2L, 50L))) shouldBe null
        offer(definition = order.copy(budgetMinor = 75),
            pending = listOf(ContractQuotaReservation("pending", "other", 2L, 50L))) shouldBe null
        val open = requireNotNull(offer(now = order.windowStartsAt))
        open.itemKey shouldBe order.itemKey
        open.accepts("viewer") { error("normal offers do not need a permission scan") } shouldBe true
    }

    @Test
    fun `confirmed and reserved items only hide the capped player's icon`() {
        val state = ResourceContractState.empty(order).copy(
            acceptedQuantity = 6, spentMinor = 150, perPlayerQuantity = mapOf("alice" to 6L),
        )
        val pending = listOf(ContractQuotaReservation("one", "alice", 2, 50), ContractQuotaReservation("two", "alice", 2, 50))
        val active = requireNotNull(offer(state = state, pending = pending))
        active.accepts("alice") { ContractRankPolicy.IDENTITY } shouldBe false
        active.accepts("bob") { error("unexpected permission scan") } shouldBe true
        active.accepts("alice") { ContractRankPolicy.MAXIMUM } shouldBe true
        val available = requireNotNull(offer(state = state, pending = pending.dropLast(1)))
        available.accepts("alice") { error("base cap covers minimum") } shouldBe true
    }

    @Test
    fun `minimum payout matches the authoritative plan for static and changing prices`() {
        for (dynamic in listOf(false, true)) {
            val definition = order.copy(dynamicPricing = dynamic)
            val state = ResourceContractState.empty(definition)
            for (policy in listOf(ContractRankPolicy.IDENTITY, ContractRankPolicy(15000, 11500), ContractRankPolicy.MAXIMUM)) {
                for (now in listOf(definition.windowStartsAt, definition.windowEndsAt - 1)) {
                    val plan = ResourceContractEngine.plan(definition, state, "quote", "alice",
                        definition.minSubmissionQuantity, now, policy = policy) as ContractSubmissionPlan.Accepted
                    for (weekly in listOf(plan.payoutMinor - 1, plan.payoutMinor, plan.payoutMinor + 1)) {
                        val shown = offer(definition, state, weekly = weekly, now = now)?.accepts("alice", { policy }) == true
                        shown shouldBe (plan.payoutMinor <= weekly)
                    }
                }
            }
        }
    }

    @Test
    fun `a full contributor table keeps existing suppliers only`() {
        val quantity = ResourceContractState.MAX_TRACKED_PLAYERS.toLong()
        val orders = order.copy(targetQuantity = 10_000, budgetMinor = 250_000)
        val state = ResourceContractState.empty(orders).copy(
            perPlayerQuantity = (1..quantity).associate { it.toString() to 1L },
            acceptedQuantity = quantity, spentMinor = quantity * 25L,
        )
        val active = requireNotNull(offer(orders, state))
        active.accepts("1") { error("only one submitted") } shouldBe true
        active.accepts("new") { error("no space") } shouldBe false
        val existing = state.copy(
            perPlayerQuantity = state.perPlayerQuantity + ("1" to 0L),
            acceptedQuantity = quantity - 1, spentMinor = (quantity - 1) * 25L,
        )
        val plan = ResourceContractEngine.plan(orders, existing, "test", "1", 2, 1_500)
        (plan is ContractSubmissionPlan.Accepted) shouldBe true
        requireNotNull(offer(orders, existing)).accepts("1") { error("existing key") } shouldBe true
    }

    private fun menu(vararg keys: String) = keys.map { ContractDeskOffer(it) { _, _ -> true } }

    private fun line(
        offers: List<ContractDeskOffer>, beat: Long, held: String? = null, name: String = "alice",
    ) = requestCard(offers, name, "food_orders", held, name, beat) { error("rank not needed") }

    @Test
    fun `asides really omit the item and all twenty three orders still get a turn`() {
        val offers = menu(*(1..23).map { "item-$it" }.toTypedArray())
        val cycle = (0L..35L).map { requireNotNull(line(offers, it)) }
        cycle.first() shouldBe DeskCard("Привет, alice!")
        cycle[1] shouldBe DeskCard("На кухню бы", "item-1")
        cycle[2] shouldBe DeskCard("Куплю", "item-2")
        cycle[3] shouldBe DeskCard("Просят добавки.")
        cycle.filterIndexed { beat, _ -> beat % 3 == 0 }.all { it.item == null } shouldBe true
        cycle.mapNotNull { it.item } shouldBe offers.map { it.itemKey } + "item-1"
        line(emptyList(), 0) shouldBe null
        for (beat in 0L..35L) {
            val card = requireNotNull(line(offers, beat, "item-22"))
            card.matchesHand shouldBe true
            card.item shouldBe if (beat % 3 == 2L) null else "item-22"
            line(offers, beat, "no-order") shouldBe line(offers, beat)
        }
        line(offers, 2, "item-22") shouldBe DeskCard("Привет, alice!", matchesHand = true)
    }

    @Test
    fun `a raw fish order uses an actual matching species and no duplicate display`() {
        val menu = menu("minecraft:cod", PaperContractItems.ANY_RAW_FISH, "minecraft:cod")
        line(menu, 1)?.item shouldBe "minecraft:cod"
        line(menu, 2)?.item shouldBe "minecraft:salmon"
        line(menu, 4)?.item shouldBe "minecraft:cod"
        for (fish in PaperContractItems.rawFishKeys) {
            line(menu, 0, fish) shouldBe DeskCard("Как раз ищу", fish, true)
        }
        line(menu, 0, "minecraft:cooked_cod") shouldBe DeskCard("Привет, alice!")
    }

    @Test
    fun `supplies are personal and only settled quantities count towards a repeat greeting`() {
        val state = ResourceContractState.empty(order).copy(
            acceptedQuantity = 4, spentMinor = 100, perPlayerQuantity = mapOf("alice" to 4L),
        )
        val pending = listOf(ContractQuotaReservation("one", "bob", 2, 50))
        val orders = listOf(requireNotNull(offer(state = state, pending = pending)))
        line(orders, 0)?.line shouldBe "А вот и alice!"
        line(orders, 0, name = "bob")?.line shouldBe "Привет, bob!"
        line(orders, 3)?.line shouldBe "С кухни спасибо!"
        line(orders, 3, name = "bob")?.line shouldBe "Просят добавки."
        line(orders, 0, order.itemKey) shouldBe DeskCard("Возьму ещё", order.itemKey, true)
        line(orders, 0, order.itemKey, "bob") shouldBe DeskCard("Как раз ищу", order.itemKey, true)
        line(orders, 1, "minecraft:diamond")?.matchesHand shouldBe false
        val capped = requireNotNull(offer(state = state.copy(
            perPlayerQuantity = mapOf("alice" to 10L), acceptedQuantity = 10, spentMinor = 250,
        )))
        requestCard(listOf(capped), "alice", order.group, order.itemKey, "alice", 1) {
            ContractRankPolicy.IDENTITY
        } shouldBe null
    }

    @Test
    fun `names are literal and only the greeting is shortened for a wide account`() {
        for (supplied in listOf(false, true)) {
            val greeting = if (supplied) "А вот и " else "Привет, "
            deskSalute("GrocerMC", supplied) shouldBe "${greeting}GrocerMC!"
            deskSalute("A_3", supplied) shouldBe "${greeting}A_3!"
            val longest = "W".repeat(16)
            deskSalute(longest, supplied) shouldBe "$longest!"
            for (bad in listOf("Nick\n", "<red>", "§1staff", "", "N".repeat(17))) {
                deskSalute(bad, supplied) shouldBe if (supplied) "А вот и ты!" else "Здравствуй!"
            }
        }
    }

    @Test
    fun `every line lasts three normal desk sweeps from the individual arrival`() {
        val early = RequestDesk.Visit(firstSweep = 101L, itemFirst = false, yaw = 90f)
        val late = RequestDesk.Visit(firstSweep = 103L, itemFirst = true, yaw = -90f)
        (103L..110L).map(early::beat) shouldBe listOf(0L, 1L, 1L, 1L, 2L, 2L, 2L, 3L)
        (103L..110L).map(late::beat) shouldBe listOf(0L, 0L, 0L, 1L, 1L, 1L, 2L, 2L)
    }

    @Test
    fun `a hand change cannot replay a greeting or displace a request`() {
        val food = "minecraft:carrot"
        val offers = menu(food)
        fun card(beat: Long, held: Boolean, itemFirst: Boolean?, offset: Int) = requireNotNull(
            requestCard(offers, "viewer", "food_orders", food.takeIf { held }, "GrocerMC", beat, offset, itemFirst) {
                error("rank not needed")
            },
        )

        // The customer picks up food right after Mateo spoke. The next two beats still need an item.
        card(3, false, false, 6).line shouldBe "Что у нас к обеду?"
        card(4, true, false, 6).item shouldBe food
        card(5, true, false, 6).item shouldBe food
        for (first in listOf(false, true)) for (offset in 0..6) {
            val opening = card(0, first, null, offset)
            (opening.item != null) shouldBe first
            val asides = mutableListOf<String>()
            for (beat in 0L..44L) {
                val held = card(beat, true, first, offset)
                val empty = card(beat, false, first, offset)
                held.matchesHand shouldBe true
                empty.matchesHand shouldBe false
                held.item shouldBe empty.item
                if (held.item == null) {
                    held.line shouldBe empty.line
                    asides.add(held.line)
                }
            }
            asides.size shouldBe 15
            asides.count { it == "Привет, GrocerMC!" } shouldBe 1
            asides.drop(1).take(4).distinct().size shouldBe 4
            asides.zipWithNext().none { (first, next) -> first == next } shouldBe true
        }
    }

    @Test
    fun `each desk names its own need and recognises a settled supplier without claiming a sale`() {
        val voices = mapOf(
            "forge_orders" to ("Кузнице бы" to "Снова к горну?"),
            "bank_orders" to ("В палату бы" to "Вот твоя запись."),
            "guild_orders" to ("Гильдии бы" to "Снова с грузом?"),
            "food_orders" to ("На кухню бы" to "С кухни спасибо!"),
            "furniture_orders" to ("Для мебели" to "Снова у станка?"),
        )
        for ((group, voice) in voices) for (offset in 0..6) {
            val offers = listOf(ContractDeskOffer("item", mapOf("regular" to 1L)) { _, _ -> true })
            fun cycle(viewer: String) = (0L..14L).map { beat ->
                requireNotNull(requestCard(offers, viewer, group, null, "GrocerMC", beat, offset) {
                    error("rank not needed")
                })
            }
            val first = cycle("new")
            val repeat = cycle("regular")
            first.first() shouldBe DeskCard("Привет, GrocerMC!")
            repeat.first() shouldBe DeskCard("А вот и GrocerMC!")
            first[1] shouldBe DeskCard(voice.first, "item")
            repeat[3] shouldBe DeskCard(voice.second)
            first.count { it.item != null } shouldBe 10
            repeat.map { it.item } shouldBe first.map { it.item }
        }
    }

    @Test
    fun `the sign faces visitors from each travel point and every other direction`() {
        // Player minus buyer X/Z from ArcRanks travel points and Origin scene homes.
        fun checkCounter(dx: Double, dz: Double) {
            val angle = Math.toRadians(requireNotNull(deskFacing(dx, dz)).toDouble())
            val x = -kotlin.math.sin(angle)
            val z = kotlin.math.cos(angle)
            inFront(dx, dz, x, z) shouldBe true
            inFront(-dx, -dz, x, z) shouldBe false
            // The quantised heading stays within half of one native rotation step.
            ((dx * x + dz * z) / kotlin.math.hypot(dx, dz) >= kotlin.math.cos(Math.PI / 256) - 1e-8) shouldBe true
        }
        checkCounter(68.5 - 70.8895, 63.5 - 62.2651)
        checkCounter(-56.5 - (-58.5), 14.5 - 14.5)
        checkCounter(55.5 - 57.6046, 34.5 - 34.3921)
        checkCounter(-55.5 - (-53.5), 57.5 - 57.5)
        checkCounter(-41.5 - (-42.5), -58.5 - (-60.5))
        for (tenth in 0..3600) {
            val rad = Math.toRadians(tenth / 10.0)
            checkCounter(-kotlin.math.sin(rad), kotlin.math.cos(rad))
        }
    }

    @Test
    fun `a direction requires a usable horizontal offset and a fixed face hides its back`() {
        deskFacing(1.0, 0.0) shouldBe -90f
        deskFacing(-1.0, 0.0) shouldBe 90f
        deskFacing(0.0, 1.0) shouldBe 0f
        deskFacing(0.0, -1.0) shouldBe -180f
        deskFacing(0.0, 0.0) shouldBe null
        deskFacing(Double.NaN, 1.0) shouldBe null
        deskFacing(0.0, Double.POSITIVE_INFINITY) shouldBe null
        inFront(4.0, .0, 1.0, .0) shouldBe true
        inFront(-4.0, .0, 1.0, .0) shouldBe false
        inFront(0.0, 4.0, 1.0, .0) shouldBe false
        inFront(1.0, 4.0, 1.0, .0) shouldBe false
        inFront(4.0, 4.0, 1.0, .0) shouldBe true
        inFront(1.0, 2.0, 1.0, .0) shouldBe false
        inFront(1.6, 2.6, 1.0, .0) shouldBe false
        inFront(3.2, 5.2, 1.0, .0) shouldBe true
        inFront(2.0, 1.0, 1.0, .0) shouldBe true
    }
}
