package ru.arc.contracts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.assertions.throwables.shouldThrow

class ContractSelectionTest : StringSpec({
    val week = ContractRotation.weekStart(1_789_344_000_000)
    val policy = ContractSelectionPolicy(true, week, 1)
    fun order(id: String, group: String = "forge", budget: Long = 1000) = ResourceContractDefinition(
        id, id, "minecraft:stone", ContractFunding.SERVER_ENVELOPE, week, week + ContractRotation.WEEK_MILLIS,
        10, budget, 100, 50, group = group, weeklyRecurring = true,
    )
    val candidates = listOf(order("forge_one"), order("forge_two"), order("guild_one", "guild"), order("guild_two", "guild"))

    "only the leader appends a full group's new orders without changing the saved draw or terms" {
        val food = (1..21).map { order("food_$it", "food_orders") }
        val catalog = food + order("food_harvest", "food_orders") + order("food_catch", "food_orders")
        val oldPolicy = policy.copy(perGroupOverrides = mapOf("food_orders" to 21))
        val newPolicy = oldPolicy.copy(perGroupOverrides = mapOf("food_orders" to 23))
        val original = ContractSelectionPlanner.plan(week, candidates + food, oldPolicy, 25_000, emptyList(), emptyList())
        val store = SelectionStore().apply { plan = original }
        val publisher = ContractSelectionPublisher(store)
        val updated = candidates + catalog.map { it.copy(payoutMinorPerUnit = 20) }
        suspend fun refresh(leader: Boolean, selection: ContractSelectionPolicy) =
            publisher.refresh(week, leader, updated, selection, 25_000, emptyList(), emptyList(), emptySet())
        refresh(false, newPolicy)
        publisher.current(week) shouldBe original
        refresh(true, oldPolicy)
        refresh(true, policy.copy(perGroupOverrides = mapOf("food_orders" to 22)))
        store.commits shouldBe 0
        refresh(true, newPolicy)
        val expanded = requireNotNull(store.plan).validated()
        expanded.orders.take(original.orders.size) shouldBe original.orders
        expanded.reasons.filterKeys { it in original.reasons } shouldBe original.reasons
        expanded.orders.drop(original.orders.size).map { it.id }.toSet() shouldBe setOf("food_harvest", "food_catch")
        refresh(true, newPolicy)
        store.commits shouldBe 1
        store.plan shouldBe expanded
    }

    "the leader can grow a saved week without repricing a single retained order" {
        val fixed = policy.copy(perGroupOverrides = mapOf("forge" to 15, "food" to 55, "workshop" to 5))
        val catalog = (1..15).map { order("forge_$it") } +
            (1..55).map { order("food_$it", "food") } + (1..5).map { order("bench_$it", "workshop") }
        val original = ContractSelectionPlanner.plan(week, catalog.take(11), policy.copy(perGroup = 3),
            48_000, emptyList(), emptyList())
        val store = SelectionStore().apply { plan = original }
        val runtime = ContractSelectionPublisher(store)
        val changed = catalog.map { it.copy(payoutMinorPerUnit = 20) }
        suspend fun refresh(leader: Boolean) =
            runtime.refresh(week, leader, changed, fixed, 75_000, emptyList(), emptyList(), emptySet())
        refresh(false)
        runtime.current(week) shouldBe original
        store.commits shouldBe 0
        refresh(true)
        val expanded = requireNotNull(runtime.current(week))
        expanded.budgetMinor shouldBe 75_000
        expanded.orders.take(3) shouldBe original.orders
        expanded.orders.map { it.id }.toSet() shouldBe catalog.map { it.id }.toSet()
        expanded.orders.drop(3).all { it.payoutMinorPerUnit == 20L } shouldBe true
        refresh(true)
        store.commits shouldBe 1
        val replica = ContractSelectionPublisher(store)
        replica.refresh(week, false, emptyList(), policy, 75_000, emptyList(), emptyList(), emptySet())
        replica.current(week) shouldBe expanded
        store.commits shouldBe 1
    }

    "expansion reserves paid and held obligations and never replaces an order to find more budget" {
        val original = ContractSelectionPlanner.plan(week, candidates, policy, 3_000, emptyList(), emptyList())
        val store = SelectionStore().apply { plan = original }
        val publisher = ContractSelectionPublisher(store)
        val held = ResourceContractRecord.empty(order("held", "bank"))
        val expanded = policy.copy(perGroupOverrides = mapOf("forge" to 2))
        publisher.refresh(week, true, candidates, expanded, 3_000, emptyList(), listOf(held), setOf(held.stateId))
        val saved = requireNotNull(store.plan).validated()
        saved.orders shouldBe original.orders + held.definitionSnapshot!!
        saved.orders.sumOf { it.budgetMinor } shouldBe 3_000L
        publisher.refresh(week, true, candidates, expanded, 3_000, emptyList(), emptyList(), emptySet())
        store.plan shouldBe saved
        store.commits shouldBe 1
    }

    "failed durable publication stays closed and retries the exact cached plan" {
        val store = SelectionStore()
        val publisher = ContractSelectionPublisher(store)
        store.fail = true
        shouldThrow<IllegalStateException> {
            publisher.refresh(week, true, candidates, policy, 2000, emptyList(), emptyList(), emptySet())
        }
        publisher.current(week) shouldBe null
        val pending = store.plan
        store.fail = false
        publisher.refresh(week, true, emptyList(), policy, 2000, emptyList(), emptyList(), emptySet())
        publisher.current(week) shouldBe pending
        val restarted = ContractSelectionPublisher(store)
        restarted.refresh(week, true, emptyList(), policy, 2000, emptyList(), emptyList(), emptySet())
        restarted.current(week) shouldBe pending
        restarted.current(week + ContractRotation.WEEK_MILLIS) shouldBe null
    }
    "a follower never creates a plan or commits it" {
        val store = SelectionStore()
        val publisher = ContractSelectionPublisher(store)
        publisher.refresh(week, false, candidates, policy, 2000, emptyList(), emptyList(), emptySet())
        store.commits shouldBe 0
        publisher.current(week) shouldBe null
        store.plan = ContractSelectionPlanner.plan(week, candidates, policy, 2000, emptyList(), emptyList())
        publisher.refresh(week, false, candidates, policy, 2000, emptyList(), emptyList(), emptySet())
        publisher.current(week) shouldBe store.plan
        store.commits shouldBe 0
    }
    "lowered envelope withdraws an incompatible published plan" {
        val store = SelectionStore()
        val publisher = ContractSelectionPublisher(store)
        publisher.refresh(week, true, candidates, policy, 2000, emptyList(), emptyList(), emptySet())
        shouldThrow<IllegalArgumentException> {
            publisher.refresh(week, true, candidates, policy, 1000, emptyList(), emptyList(), emptySet())
        }
        publisher.current(week) shouldBe null
    }
    "legacy held records resolve and validate against a retained candidate" {
        val original = candidates.first()
        val legacy = ResourceContractRecord.empty(original).copy(definitionSnapshot = null)
        val plan = ContractSelectionPlanner.plan(week, candidates, policy, 2000, emptyList(), listOf(legacy), setOf(legacy.stateId))
        plan.orders.first() shouldBe original
        shouldThrow<IllegalArgumentException> {
            ContractSelectionPlanner.plan(week, emptyList(), policy, 2000, emptyList(), listOf(legacy), setOf(legacy.stateId))
        }
    }
    "serialized plans retain definitions reasons and window identity" {
        val plan = ContractSelectionPlanner.plan(week, candidates, policy, 2000, emptyList(), emptyList())
        val gson = com.google.gson.Gson()
        gson.fromJson(gson.toJson(plan), ContractSelectionPlan::class.java).validated() shouldBe plan
        shouldThrow<IllegalArgumentException> { plan.copy(budgetMinor = 1).validated() }
        shouldThrow<IllegalArgumentException> { ContractSelectionPolicy(true, week + 1, 1) }
    }
    "selection is deterministic under catalog reorder and respects each group" {
        val first = ContractSelectionPlanner.plan(week, candidates, policy, 2000, emptyList(), emptyList())
        first shouldBe ContractSelectionPlanner.plan(week, candidates.reversed(), policy, 2000, emptyList(), emptyList())
        first.orders.map { it.group }.toSet() shouldBe setOf("forge", "guild")
        first.orders.sumOf { it.budgetMinor } shouldBe 2000L
        first.orders.all { it.payoutMinorPerUnit == 10L && it.perPlayerQuantityCap == 50L } shouldBe true
    }
    "weekly rotation retains the existing lowercase SHA-256 ranking" {
        val catalog = (0 until 24).map { order("forge_${it.toString().padStart(2, '0')}") }
        val expected = listOf(
            listOf("forge_10", "forge_22", "forge_19", "forge_05", "forge_00", "forge_15", "forge_17", "forge_02", "forge_13"),
            listOf("forge_16", "forge_06", "forge_14", "forge_19", "forge_10", "forge_18", "forge_03", "forge_07", "forge_13"),
        )
        expected.forEachIndexed { offset, ids ->
            val plan = ContractSelectionPlanner.plan(
                week + offset * ContractRotation.WEEK_MILLIS, catalog.reversed(), policy.copy(perGroup = 9),
                9000, emptyList(), emptyList(),
            )
            plan.orders.map { it.id } shouldBe ids
        }
    }
    "next week prioritizes candidates absent from the previous selection" {
        val first = ContractSelectionPlanner.plan(week, candidates, policy, 2000, emptyList(), emptyList())
        val next = ContractSelectionPlanner.plan(week + ContractRotation.WEEK_MILLIS, candidates, policy, 2000, listOf(first), emptyList())
        next.orders.map { it.id }.intersect(first.orders.map { it.id }.toSet()).isEmpty() shouldBe true
    }
    "budget remains bounded and future candidates never open early" {
        val future = order("future_one", "future").copy(windowStartsAt = week + ContractRotation.WEEK_MILLIS,
            windowEndsAt = week + 2 * ContractRotation.WEEK_MILLIS)
        val plan = ContractSelectionPlanner.plan(week, candidates + future, policy, 1500, emptyList(), emptyList())
        plan.orders.size shouldBe 1
        plan.orders.none { it.id == future.id } shouldBe true
    }
    "held obligations preserve their original definition even after catalog removal" {
        val original = order("removed_one")
        val record = ResourceContractRecord.empty(original)
        val plan = ContractSelectionPlanner.plan(week, candidates, policy, 2000, emptyList(), listOf(record), setOf(record.stateId))
        plan.orders.first() shouldBe original
        plan.reasons[original.id] shouldBe "existing-obligation"
        plan.orders.count { it.group == "forge" } shouldBe 1
        plan.orders.sumOf { it.budgetMinor } shouldBe 2000L
    }
})

private class SelectionStore : ContractSelectionPersistence {
    var plan: ContractSelectionPlan? = null
    var fail = false
    var commits = 0
    override fun find(week: Long) = plan?.takeIf { it.weekStartsAt == week }
    override suspend fun commit(plan: ContractSelectionPlan) {
        this.plan = plan
        commits++
        check(!fail) { "Simulated failed durable write" }
    }
}
