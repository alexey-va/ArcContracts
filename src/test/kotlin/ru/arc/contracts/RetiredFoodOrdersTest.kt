package ru.arc.contracts

import com.google.gson.Gson
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import ru.arc.repository.CachedRepository
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture

class RetiredFoodOrdersTest {
    private val week = ContractRotation.weekStart(System.currentTimeMillis())
    private val now = week + 1_000L
    private val food = "food_orders"
    private val old = listOf(order("food_prepared_food", "arc:prepared_food"), order("food_produce", "arc:produce"))
    private val current = listOf(order("food_bread", "minecraft:bread"), order("food_harvest", "arc:custom_harvest"),
        order("food_catch", "arc:custom_catch"), order("guild_wheat", "minecraft:wheat").copy(group = "guild_orders"))
    private val saved = ContractSelectionPlan(week, 6_000, old + current,
        (old + current).associate { it.id to "catalog-rotation" }).validated()

    private fun order(id: String, key: String) = ResourceContractDefinition(
        id, id, key, ContractFunding.SERVER_ENVELOPE, week, week + ContractRotation.WEEK_MILLIS,
        100, 1_000, 10, 10, group = food, weeklyRecurring = true, dynamicPricing = true,
    )

    @Test
    fun `a saved draw keeps both envelopes without replacements and the next draw excludes the old keys`() {
        val policy = ContractSelectionPolicy(true, week, 1, mapOf(food to 3))
        val store = object : ContractSelectionPersistence {
            override fun find(week: Long) = saved
            override suspend fun commit(plan: ContractSelectionPlan) { plan shouldBe saved }
        }
        val publisher = ContractSelectionPublisher(store)
        val changed = current.drop(1) + order("spare", "minecraft:carrot")
        for (leader in listOf(true, false)) {
            runBlocking { publisher.refresh(week, leader, changed, policy, 6_000, emptyList(), emptyList(), emptySet()) }
            publisher.current(now) shouldBe saved
        }
        val next = ContractSelectionPlanner.plan(week + ContractRotation.WEEK_MILLIS, saved.orders,
            policy.copy(perGroupOverrides = mapOf(food to 5)), 6_000, listOf(saved), emptyList())
        next.orders.map { it.id }.toSet() shouldBe current.map { it.id }.toSet()
    }

    @Test
    fun `leader hides only retired items from the saved week and rejects pre-update quotes`() {
        withContractsManager(mode = ContractsMode.ENFORCE) { _, redis ->
            Files.writeString(ContractsRuntime.legacyDataPath.resolve("modules/contracts.yml"), """
                server-weekly-budget: "60.00"
                selection:
                  enabled: true
                  starts-at: "${Instant.ofEpochMilli(week)}"
                  group-order-counts:
                    food_orders: 3
                orders:
                  food_prepared_food:
                    enabled: false
                  food_produce:
                    enabled: false
                  food_bread:
                    enabled: false
            """.trimIndent(), StandardOpenOption.APPEND)
            every { redis.loadMap("arc.contracts.v1") } returns CompletableFuture.completedFuture(
                current.map(ResourceContractRecord::empty).associate { it.id() to ContractsRuntime.gson.toJson(it) },
            )
            every { anyConstructed<ContractSelectionRuntime>().start() } just Runs
            every { anyConstructed<ContractSelectionRuntime>().current(any()) } returns saved
            val payment = ContractPayments("ready", mockk())
            val player = mockk<Player> {
                every { uniqueId } returns UUID.randomUUID()
                every { hasPermission(any<String>()) } returns false
            }
            mockkObject(ContractsRuntime, ContractOriginGate)
            try {
                every { ContractsRuntime.payments } returns payment
                every { ContractsRuntime.background<Unit>(any()) } answers {
                    CompletableFuture.completedFuture(firstArg<() -> Unit>()())
                }
                every { ContractOriginGate.canSubmit(player, food) } returns true
                ContractsManager.init()
                ContractsManager.reload()
                CachedRepository.allStats().single { it.repoId == "contracts" }.cacheSize shouldBe current.size
                ContractsManager.submissionsEnabled() shouldBe true
                val service = ArcContractsServiceProvider(mockk { every { server } returns Bukkit.getServer() })
                service.boardSnapshot().contracts.map { it.id } shouldBe current.map { it.id }
                ContractsManager.commandState().orders shouldBe current.size
                val expectedFood = current.filter { it.group == food }
                ContractsManager.currentPlayerViews(player.uniqueId, food).map { it.contract.id } shouldBe expectedFood.map { it.id }
                ContractsManager.deskOffers(food, now).map { it.itemKey } shouldBe expectedFood.map { it.itemKey }
                val selection = ContractsManager.summary()["selection"] as Map<*, *>
                val active = selection["current"] as Map<*, *>
                active["allocatedMinor"] shouldBe 6_000L
                (active["orders"] as List<*>).map { (it as Map<*, *>)["id"] } shouldBe current.map { it.id }
                requireNotNull(ContractsManager.quote(player, "food_bread", 1))
                for (retired in old) {
                    ContractsManager.quote(player, retired.id, 1) shouldBe null
                    val quote = ContractSubmissionQuote(retired.id, week, player.uniqueId.toString(), 1, 100, 0,
                        System.currentTimeMillis())
                    ContractsManager.submit(player, quote, offeredInventory = mockk()).join() shouldBe
                        ContractSubmissionOutcome.Rejected(SubmissionRejection.INVALID_REQUEST)
                }
                ContractsManager.journalSummary().totalRecords shouldBe 0
            } finally { unmockkObject(ContractsRuntime, ContractOriginGate) }
        }
    }

    @Test
    fun `a replica without selection hides retired state snapshots while retaining their spend`() {
        withContractsManager(leaderServer = "spawn") { _, redis ->
            Files.writeString(ContractsRuntime.legacyDataPath.resolve("modules/contracts.yml"),
                "server-weekly-budget: \"60.00\"\n", StandardOpenOption.APPEND)
            val records = saved.orders.map(ResourceContractRecord::empty).toMutableList()
            val spent = ContractMarketPricing.payoutMinor(old.first(), 0, 2, now)
            records[0] = records[0].copy(state = records[0].state.copy(acceptedQuantity = 2,
                perPlayerQuantity = mapOf("player" to 2L), spentMinor = spent, revision = 1))
            every { redis.loadMap("arc.contracts.v1") } returns CompletableFuture.completedFuture(
                records.associate { it.id() to ContractsRuntime.gson.toJson(it) },
            )
            every { anyConstructed<ContractSelectionRuntime>().start() } just Runs
            mockkObject(ContractsRuntime)
            try {
                every { ContractsRuntime.background<Unit>(any()) } answers {
                    CompletableFuture.completedFuture(firstArg<() -> Unit>()())
                }
                ContractsManager.init()
                ContractsManager.currentViews().map { it.id } shouldBe current.map { it.id }.sorted()
                ContractsManager.summary()["remainingWeeklyBudgetMinor"] shouldBe 6_000L - spent
                ContractsManager.weeklyLeaderboard().join().entries.single().quantity shouldBe 2L
            } finally { unmockkObject(ContractsRuntime) }
        }
    }

    @Test
    fun `old paid and interrupted submissions preserve their exact quotes reservations and receipts`() {
        for (definition in old) {
            val state = ResourceContractState.empty(definition)
            ResourceContractEngine.plan(definition, state, "fresh", "player", 2, now) shouldBe
                ContractSubmissionPlan.Rejected(SubmissionRejection.CONTRACT_NOT_OPEN)
            val payout = ContractMarketPricing.payoutMinor(definition, 0, 2, now, ContractRankPolicy.MAXIMUM)
            val accepted = ContractSubmissionPlan.Accepted("old-sale", "player", 2, 2, payout, 0, now,
                payoutBasisPoints = ContractRankPolicy.MAX_PAYOUT_BASIS_POINTS)
            val payload = EscrowedItemPayload.capture(definition.itemKey, 2, byteArrayOf(1, 2, 3))
            val journal = ContractSubmissionJournalEngine
            val prepared = journal.prepare(definition, accepted, listOf(payload), now)
            val escrow = journal.confirmItemsEscrowed(journal.beginItemRemoval(prepared, now), now)
            val started = journal.beginPayment(escrow, 100, now)
            val held = journal.recoverInterrupted(started, now)
            held.status shouldBe ContractSubmissionJournalStatus.MANUAL_REVIEW
            held.itemPayloads shouldBe listOf(payload)
            ContractRotation.remainingBudget(6_000, emptyList(), listOf(held), now) shouldBe 6_000L - payout
            val gson = Gson()
            val paid = gson.fromJson(gson.toJson(journal.confirmPaid(started, 100 + payout, "receipt", now)),
                ContractSubmissionJournalRecord::class.java).validated()
            val recovery = ContractSubmissionRecoveryEngine.recoverPaid(requireNotNull(paid.definitionSnapshot), state, paid, now)
            val committed = recovery.commit
            committed.receipt.payoutMinor shouldBe payout
            recovery.journal.status shouldBe ContractSubmissionJournalStatus.CONTRACT_COMMITTED
            recovery.journal.itemPayloads shouldBe listOf(payload)
            val record = ResourceContractRecord.empty(definition).copy(state = committed.state)
            ContractRotation.remainingBudget(6_000, listOf(record), listOf(paid), now) shouldBe 6_000L - payout
            ContractSubmissionRecoveryEngine.recoverPaid(definition, committed.state, paid, now).commit.changed shouldBe false
            ResourceContractEngine.plan(definition, committed.state, "old-sale", "player", 2, now) shouldBe
                ContractSubmissionPlan.Duplicate(committed.receipt)
        }
    }
}
