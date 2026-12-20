package ru.arc.contracts

import com.google.gson.Gson
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.Runs
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import ru.arc.redis.ChannelListener
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration.Companion.seconds

class ContractSubmissionJournalAuditCacheTest : StringSpec({
    val definition = ResourceContractDefinition(
        id = "audit_stone",
        displayName = "Audit stone",
        itemKey = "minecraft:stone",
        funding = ContractFunding.SERVER_ENVELOPE,
        windowStartsAt = 1_000L,
        windowEndsAt = 20_000L,
        payoutMinorPerUnit = 250L,
        budgetMinor = 25_000L,
        targetQuantity = 100L,
        perPlayerQuantityCap = 40L,
        dynamicPricing = true,
    )
    val gson = Gson()

    fun payload(): EscrowedItemPayload =
        EscrowedItemPayload.capture(definition.itemKey, 8, byteArrayOf(1, 2, 3))

    fun prepared(payloads: List<EscrowedItemPayload> = listOf(payload())): ContractSubmissionJournalRecord {
        val plan = ResourceContractEngine.plan(
            definition, ResourceContractState.empty(definition), "audit-submission", "player-1", 8, 1_500L,
        ) as ContractSubmissionPlan.Accepted
        return ContractSubmissionJournalEngine.prepare(definition, plan, payloads, 1_500L)
    }

    "read validation is bounded and invalidated by a new policy or in-place map changes" {
        val receipt = ContractSubmissionReceipt("receipt", "player", 2L, 500L, 1_500L)
        val quantities = mutableMapOf("player" to 2L)
        val receipts = mutableMapOf(receipt.submissionId to receipt)
        val state = ResourceContractState.empty(definition).copy(
            acceptedQuantity = 2L, spentMinor = 500L, perPlayerQuantity = quantities, recentReceipts = receipts,
        )
        val source = ResourceContractRecord(ResourceContractRecord.stateId(definition.id, definition.windowStartsAt), state)
        val checked = ContractsManager.CheckedOrder.forView(definition, source, null, 0)
        (ContractsManager.CheckedOrder.forView(definition, source, checked, 0) === checked) shouldBe true
        val beyondLimit = ContractsManager.CheckedOrder.forView(definition, source, null, ContractsConfig.MAX_CONFIGURED_ORDERS)
        (ContractsManager.CheckedOrder.forView(definition, source, beyondLimit, ContractsConfig.MAX_CONFIGURED_ORDERS) === beyondLimit) shouldBe false
        shouldThrow<IllegalArgumentException> {
            ContractsManager.CheckedOrder.forView(definition.copy(payoutMinorPerUnit = 100L), source, checked, 0)
        }.message shouldBe "Contract state quantity and spend disagree"
        quantities["player"] = 1L
        checked.state.perPlayerQuantity["player"] shouldBe 2L
        shouldThrow<IllegalArgumentException> {
            ContractsManager.CheckedOrder.forView(definition, source, checked, 0)
        }.message shouldBe "Player quantities do not equal accepted quantity"
        quantities["player"] = 2L
        receipts[receipt.submissionId] = receipt.copy(payoutMinor = 1L)
        checked.state.recentReceipts[receipt.submissionId] shouldBe receipt
        shouldThrow<IllegalArgumentException> {
            ContractsManager.CheckedOrder.forView(definition, source, checked, 0)
        }.message shouldBe "Contract receipt quantity and payout disagree"
        receipts[receipt.submissionId] = receipt
        (ContractsManager.CheckedOrder.forView(definition, source, checked, 0) === checked) shouldBe true
    }

    "oversized replicated histories fail before map comparison or copying" {
        class History<T>(private val limit: Int) : AbstractMap<String, T>() {
            var oversized = false
            override val size get() = if (oversized) limit + 1 else 0
            override val entries: Set<Map.Entry<String, T>>
                get() = if (oversized) error("Oversized history was traversed") else emptySet()
        }
        val quantities = History<Long>(ResourceContractState.MAX_TRACKED_PLAYERS)
        val receipts = History<ContractSubmissionReceipt>(ResourceContractState.MAX_RECENT_RECEIPTS)
        val empty = ResourceContractRecord.empty(definition)
        val source = empty.copy(state = empty.state.copy(perPlayerQuantity = quantities, recentReceipts = receipts))
        val checked = ContractsManager.CheckedOrder.forView(definition, source, null, 0)
        for ((history, name, maximum) in listOf(
            Triple(quantities, "player", ResourceContractState.MAX_TRACKED_PLAYERS),
            Triple(receipts, "receipt", ResourceContractState.MAX_RECENT_RECEIPTS),
        )) {
            history.oversized = true
            for (previous in listOf(null, checked)) {
                shouldThrow<IllegalArgumentException> {
                    ContractsManager.CheckedOrder.forView(definition, source, previous, 0)
                }.message shouldBe "Contract $name history exceeds $maximum entries"
            }
            history.oversized = false
        }
    }

    "unchanged snapshots reuse validated receipts but same-revision replacements are checked again" {
        val now = System.currentTimeMillis()
        val order = definition.copy(windowStartsAt = now - 60_000L, windowEndsAt = now + 60_000L)
        val receipt = ContractSubmissionReceipt("receipt", "player", 2L, 500L, now)
        val state = ResourceContractState.empty(order).copy(
            acceptedQuantity = 2L, spentMinor = 500L, perPlayerQuantity = mapOf("player" to 2L),
            recentReceipts = mapOf(receipt.submissionId to receipt), revision = 1L,
        )
        val record = ResourceContractRecord(ResourceContractRecord.stateId(order.id, order.windowStartsAt), state, order)
        withContractsManager(leaderServer = "spawn") { _, redis ->
            val channel = "arc.contracts.v1.update"
            val updates = slot<ChannelListener>()
            every { redis.registerChannelUnique(channel, capture(updates)) } just Runs
            every { anyConstructed<ContractSelectionRuntime>().start() } just Runs
            every { redis.loadMap("arc.contracts.v1") } returns CompletableFuture.completedFuture(mapOf(record.id() to gson.toJson(record)))
            ContractsManager.init()
            mockkObject(ContractMarketPricing)
            try {
                repeat(3) { ContractsManager.refreshReadModels() }
                verify(exactly = 2) { ContractMarketPricing.payoutAllowed(order, 2L, 500L, any()) }
                verify(exactly = 3) { ContractMarketPricing.payoutMinor(order, 2L, 1L, any(), any()) }
            } finally {
                unmockkObject(ContractMarketPricing)
            }
            fun replicate(replacement: ResourceContractRecord) {
                val message = mapOf("type" to "UPDATE", "id" to replacement.id(), "data" to gson.toJson(replacement))
                updates.captured.consume(channel, gson.toJson(message), "spawn")
            }
            runBlocking {
                replicate(record.copy(state = state.copy(recentReceipts = mapOf(receipt.submissionId to receipt.copy(payoutMinor = 1L)))))
                eventually(5.seconds) {
                    runCatching { ContractsManager.refreshReadModels() }.exceptionOrNull()?.message shouldBe
                        "Contract receipt quantity and payout disagree"
                }
                replicate(record.copy(state = state.copy(status = ContractStatus.PAUSED)))
                eventually(5.seconds) {
                    ContractsManager.refreshReadModels()
                    ContractsManager.currentViews().single().status shouldBe "paused"
                }
            }
        }
    }

    "replica read models reuse the audit and reserve only uncommitted submissions for the visible window" {
        val now = System.currentTimeMillis()
        val current = definition.copy(windowStartsAt = now - 60_000L, windowEndsAt = now + 60_000L)
        val previous = definition.copy(windowStartsAt = now - 180_000L, windowEndsAt = current.windowStartsAt)
        val quoteAt = current.windowStartsAt + 1
        fun plan(id: String, order: ResourceContractDefinition) = ResourceContractEngine.plan(
            order, ResourceContractState.empty(order), id, "player-1", 8, order.windowStartsAt + 1,
        ) as ContractSubmissionPlan.Accepted
        fun journal(order: ResourceContractDefinition, plan: ContractSubmissionPlan.Accepted) =
            ContractSubmissionJournalEngine.prepare(order, plan, listOf(payload()), plan.plannedAt)

        val pending = journal(current, plan("pending", current))
        val cancelled = ContractSubmissionJournalEngine.cancelPrepared(journal(current, plan("cancelled", current)), "cancelled", now)
        val committedPlan = plan("committed", current)
        val committed = ResourceContractEngine.commit(current, ResourceContractState.empty(current), committedPlan, now)
        val state = ResourceContractRecord(ResourceContractRecord.stateId(current.id, current.windowStartsAt), committed.state, current)
        val records = listOf(pending, cancelled, journal(current, committedPlan), journal(previous, plan("previous", previous)))

        withContractsManager(leaderServer = "spawn") { _, redis ->
            val channel = "arc.contract-submissions.v1.update"
            val updates = slot<ChannelListener>()
            every { redis.registerChannelUnique(channel, capture(updates)) } just Runs
            every { anyConstructed<ContractSelectionRuntime>().start() } just Runs
            every { redis.loadMap("arc.contracts.v1") } returns CompletableFuture.completedFuture(mapOf(state.id() to gson.toJson(state)))
            every { redis.loadMap("arc.contract-submissions.v1") } returns CompletableFuture.completedFuture(
                records.associate { it.id() to gson.toJson(it) },
            )
            ContractsManager.init()
            mockkObject(ContractMarketPricing)
            try {
                repeat(2) { ContractsManager.refreshReadModels() }
                val view = ContractsManager.currentViews().single()
                view.acceptedQuantity shouldBe committedPlan.acceptedQuantity
                view.reservedQuantity shouldBe pending.acceptedQuantity
                view.reservedMinor shouldBe pending.payoutMinor
                view.contributors shouldBe 1
                ContractsManager.journalSummary().totalRecords shouldBe 4
                verify(exactly = 3) { ContractMarketPricing.payoutMinor(current, 0L, 8L, quoteAt, any()) }
            } finally {
                unmockkObject(ContractMarketPricing)
            }

            fun replicate(record: ContractSubmissionJournalRecord, corrupt: Boolean = false, origin: String = "spawn") {
                val data = gson.toJsonTree(record).asJsonObject
                if (corrupt) data.getAsJsonArray("itemPayloads")[0].asJsonObject.addProperty("serializedSha256", "0".repeat(64))
                val message = mapOf("type" to "UPDATE", "id" to record.id(), "data" to data.toString())
                updates.captured.consume(channel, gson.toJson(message), origin)
            }
            fun awaitViews(reserved: Long, error: String?) = runBlocking {
                eventually(5.seconds) {
                    runCatching { ContractsManager.refreshReadModels() }.exceptionOrNull()?.message shouldBe error
                    ContractsManager.currentViews().single().reservedQuantity shouldBe reserved
                }
            }
            val digestMismatch = "Escrow item payload digest mismatch"
            val oldTerminal = ContractSubmissionJournalEngine.cancelPrepared(records.last(), "cancelled", now)
            replicate(oldTerminal, corrupt = true)
            awaitViews(8L, digestMismatch)
            ContractsManager.commandState().auditFailed shouldBe true
            ContractsManager.commandState().journalRecords shouldBe null
            val next = journal(current, plan("next", current))
            // A stale local cancellation must not release another pending reservation.
            replicate(ContractSubmissionJournalEngine.cancelPrepared(pending, "cancelled", now), origin = "TEST-SERVER")
            replicate(next)
            awaitViews(16L, digestMismatch)
            replicate(oldTerminal)
            awaitViews(16L, null)
            ContractsManager.commandState().auditFailed shouldBe false
            ContractsManager.commandState().journalRecords shouldBe 5
            val currentTerminal = ContractSubmissionJournalEngine.cancelPrepared(next, "cancelled", now)
            replicate(currentTerminal, corrupt = true)
            awaitViews(16L, digestMismatch)
            replicate(currentTerminal)
            awaitViews(8L, null)
        }
    }

    "unchanged refresh skips validation payload decode and historical pricing while advancing age" {
        val payload = spyk(payload())
        val record = spyk(prepared(listOf(payload)))
        val cache = ContractSubmissionJournalAudit.Cache()
        clearMocks(payload, record)
        mockkObject(ContractMarketPricing)
        try {
            val first = cache.summarize(listOf(record), now = 3_500L)
            val later = cache.summarize(listOf(record), now = 6_500L, available = false)

            first.oldestAttentionAgeSeconds shouldBe 2L
            later shouldBe first.copy(available = false, oldestAttentionAgeSeconds = 5L)
            verify(exactly = 1) { record.validated() }
            // decodedBytes validates the same bytes it returns; no second digest pass is needed.
            verify(exactly = 1) { payload.decodedBytes() }
            verify(exactly = 0) { payload.validated() }
            verify(exactly = 1) { ContractMarketPricing.payoutMinor(any(), any(), any(), any(), any()) }
        } finally {
            unmockkObject(ContractMarketPricing)
        }
    }

    "validates Redis replacements with the same id and revision and never caches failed checks" {
        val original = prepared()
        val cache = ContractSubmissionJournalAudit.Cache()
        cache.summarize(listOf(original), 2_000L)
        val replacement = spyk(gson.fromJson(gson.toJson(original), ContractSubmissionJournalRecord::class.java))
        cache.summarize(listOf(replacement), 2_000L)
        cache.summarize(listOf(replacement), 3_000L)
        verify(exactly = 1) { replacement.validated() }

        val badPayloadJson = gson.toJsonTree(original).asJsonObject
        badPayloadJson.getAsJsonArray("itemPayloads")[0].asJsonObject.addProperty("serializedSha256", "0".repeat(64))
        val badPayload = gson.fromJson(badPayloadJson, ContractSubmissionJournalRecord::class.java)
        val badQuoteJson = gson.toJsonTree(original).asJsonObject
        badQuoteJson.addProperty("payoutMinor", original.payoutMinor + 1L)
        val badQuote = gson.fromJson(badQuoteJson, ContractSubmissionJournalRecord::class.java)

        listOf(
            badPayload to "Escrow item payload digest mismatch",
            badQuote to "Journal payout does not equal its immutable marginal quote",
        ).forEach { (invalid, message) ->
            invalid.submissionId shouldBe original.submissionId
            invalid.revision shouldBe original.revision
            shouldThrow<IllegalArgumentException> {
                ContractSubmissionJournalAudit.Cache().summarize(listOf(invalid), 3_000L)
            }.message shouldBe message
            repeat(2) {
                shouldThrow<IllegalArgumentException> { cache.summarize(listOf(invalid), 3_000L) }
                    .message shouldBe message
            }
        }
        cache.summarize(listOf(replacement), 4_000L).totalRecords shouldBe 1
        verify(exactly = 1) { replacement.validated() }
    }

    "detects in-place payload list replacement on a previously validated record" {
        val payloads = mutableListOf(payload())
        val record = prepared(payloads)
        val cache = ContractSubmissionJournalAudit.Cache()
        cache.summarize(listOf(record), 2_000L)
        val invalidJson = gson.toJsonTree(payloads.single()).asJsonObject
        invalidJson.addProperty("serializedSha256", "0".repeat(64))
        payloads[0] = gson.fromJson(invalidJson, EscrowedItemPayload::class.java)

        repeat(2) {
            shouldThrow<IllegalArgumentException> { cache.summarize(listOf(record), 3_000L) }
                .message shouldBe "Escrow item payload digest mismatch"
        }
    }

    "evicts removed records and clears validation at the runtime boundary" {
        val record = spyk(prepared())
        val cache = ContractSubmissionJournalAudit.Cache()
        cache.summarize(listOf(record), 2_000L)
        cache.summarize(emptyList(), 3_000L).totalRecords shouldBe 0
        cache.summarize(listOf(record), 4_000L).totalRecords shouldBe 1
        verify(exactly = 2) { record.validated() }
        cache.clear()
        cache.summarize(listOf(record), 5_000L)
        verify(exactly = 3) { record.validated() }
    }

    "recomputes status exposure and preserves audit bounds after cache hits" {
        val record = prepared()
        val cache = ContractSubmissionJournalAudit.Cache()
        cache.summarize(listOf(record), 2_000L)
        val escrowed = ContractSubmissionJournalEngine.confirmItemsEscrowed(
            ContractSubmissionJournalEngine.beginItemRemoval(record, 2_100L), 2_200L,
        )
        val review = ContractSubmissionJournalEngine.recoverInterrupted(
            ContractSubmissionJournalEngine.beginPayment(escrowed, 10_000L, 2_300L), 2_400L,
        )
        cache.summarize(listOf(review), 5_000L) shouldBe
            ContractSubmissionJournalAudit.summarize(listOf(review), 5_000L)
        cache.summarize(listOf(review), 8_000L) shouldBe
            ContractSubmissionJournalAudit.summarize(listOf(review), 8_000L)
        shouldThrow<IllegalArgumentException> { cache.summarize(listOf(review, review), 8_000L) }
            .message shouldBe "Contract submission journal contains duplicate ids"
        shouldThrow<IllegalArgumentException> { cache.summarize(listOf(review), -1L) }
            .message shouldBe "Journal audit timestamp must be non-negative"
        shouldThrow<IllegalArgumentException> {
            cache.summarize(List(ContractSubmissionJournalAudit.MAX_NETWORK_RECORDS + 1) { review }, 8_000L)
        }.message shouldBe "Contract submission journal exceeds its network record limit"
    }
})
