package ru.arc.contracts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.shouldBeExactly
import io.kotest.matchers.shouldBe
import ru.arc.metrics.core.MetricPoint
import ru.arc.paper.api.ArcMetricCounter
import ru.arc.paper.api.ArcMetricGauge
import ru.arc.paper.api.ArcMetricTimer
import ru.arc.paper.api.ArcMetricsScope
import ru.arc.paper.api.ArcMetricsService
import java.util.concurrent.TimeUnit

class ContractMetricSnapshotPublisherTest : StringSpec({
    "publishes more than the default budget and replaces stale snapshot series" {
        val publisher = ContractMetricSnapshotPublisher()
        val service = RecordingMetricsService()
        val views = (0 until 30).map { metricView("metric_contract_$it") }
        val points = metricPoints(views)
        val viewPoints = points.filter { it.tags["contract"] in views.map(ResourceContractView::id) }
        viewPoints.size shouldBe 360

        publisher.attach(service)
        publisher.publish { points }
        service.requestedBudgets shouldBe listOf("arc-contracts" to 2048)
        service.activeContractPoints(views) shouldBe viewPoints.size

        val initialScope = service.scopes.single()
        val contributors = service.activeGauge("arc_contract_contributors", mapOf("contract" to views.first().id))
        val unconfirmed = points.count { it.value == 0.0 }
        repeat(2) { publisher.publish { metricPoints(views) } }
        initialScope.lookups shouldBe points.size + 2 * unconfirmed
        publisher.publish { metricPoints(views.mapIndexed { index, view -> if (index == 0) view.copy(contributors = 4) else view }) }
        initialScope.lookups shouldBe points.size + 3 * unconfirmed
        service.scopes.single() shouldBe initialScope
        service.activeGauge("arc_contract_contributors", mapOf("contract" to views.first().id)) shouldBe contributors
        contributors.value() shouldBeExactly 4.0

        val statusChanged = views.mapIndexed { index, view -> if (index == 0) view.copy(status = "paused") else view }
        publisher.publish { metricPoints(statusChanged) }
        initialScope.closed shouldBe true
        service.activeContractPoints(statusChanged) shouldBe 360
        service.hasActiveGauge("arc_contract_status", mapOf("contract" to views.first().id, "status" to "open")) shouldBe false
        service.hasActiveGauge("arc_contract_status", mapOf("contract" to views.first().id, "status" to "paused")) shouldBe true

        val removedContract = statusChanged.last().id
        val remaining = statusChanged.dropLast(1)
        publisher.publish { metricPoints(remaining) }
        service.activeContractPoints(remaining) shouldBe 348
        service.hasAnyActiveContractGauge(removedContract) shouldBe false

        val reload = RecordingMetricsService()
        publisher.attach(reload)
        publisher.publish { metricPoints(remaining) }
        reload.requestedBudgets shouldBe listOf("arc-contracts" to 2048)
        reload.activeContractPoints(remaining) shouldBe 348
        publisher.close()
        reload.activeGaugeCount() shouldBe 0
    }

    "tag order does not retire gauges but in-place tag changes and reload do" {
        val publisher = ContractMetricSnapshotPublisher()
        val service = RecordingMetricsService()
        val tags = linkedMapOf("contract" to "sale", "status" to "open")
        val first = MetricPoint("arc_contract_status", "Contract status", 1.0, tags)
        val second = MetricPoint("arc_contracts_enabled", "Enabled", 1.0)
        publisher.publish { error("No metrics provider") }
        publisher.attach(service)
        publisher.publish { listOf(first, second) }
        val original = service.scopes.single()
        publisher.publish { listOf(first.copy(tags = tags.toList().reversed().toMap()), second) }
        original.lookups shouldBe 2
        publisher.publish { listOf(second.copy(value = 0.0), first) }
        service.scopes.single() shouldBe original
        service.activeGauge(second.name, emptyMap()).value() shouldBeExactly 0.0
        tags["status"] = "paused"
        publisher.publish { listOf(second, first) }
        original.closed shouldBe true
        service.hasActiveGauge(first.name, tags) shouldBe true
        service.activeGaugeCount() shouldBe 2
        publisher.publish { emptyList() }
        service.activeGaugeCount() shouldBe 0
        publisher.publish {
            publisher.attach(service)
            listOf(first)
        }
        service.activeGaugeCount() shouldBe 0
        publisher.publish { listOf(second) }
        service.activeGaugeCount() shouldBe 1
        publisher.close()
        publisher.publish { error("Retired provider") }
    }

    "oversized replica snapshots leave admission to the provider and retire even when repeated" {
        val publisher = ContractMetricSnapshotPublisher()
        val service = RecordingMetricsService()
        val points = (0..2048).map { MetricPoint("arc_contract_status", "Status", 1.0, mapOf("contract" to "sale_$it")) }
        publisher.attach(service)
        publisher.publish { points.take(1) }
        val original = service.scopes.single()
        publisher.publish { points }
        original.closed shouldBe true
        val first = service.scopes.last()
        first.lookups shouldBe points.size
        publisher.publish { points }
        first.closed shouldBe true
        val second = service.scopes.last()
        second.lookups shouldBe points.size
        publisher.publish { points.take(1) }
        second.closed shouldBe true
        service.activeGaugeCount() shouldBe 1
        publisher.publish { points.take(1) }
        service.scopes.last().lookups shouldBe 1
        publisher.close()
    }

    "temporary provider exhaustion does not permanently lose a zero gauge" {
        val publisher = ContractMetricSnapshotPublisher()
        val service = RecordingMetricsService()
        publisher.attach(service)
        val scope = service.scopes.single()
        val point = MetricPoint("arc_contracts_enabled", "Enabled", 0.0)
        scope.exhausted = true
        publisher.publish { listOf(point) }
        publisher.publish { listOf(point.copy(value = 1.0)) }
        service.activeGaugeCount() shouldBe 0
        scope.exhausted = false
        publisher.publish { listOf(point) }
        service.activeGaugeCount() shouldBe 1
        publisher.publish { listOf(point.copy(value = 1.0)) }
        scope.lookups shouldBe 4
        publisher.publish { listOf(point) }
        scope.lookups shouldBe 4
        service.activeGauge(point.name, emptyMap()).value() shouldBeExactly 0.0
        publisher.close()
    }
})

private fun metricPoints(views: List<ResourceContractView>): List<MetricPoint> =
    ContractsMetrics.points(
        enabled = true,
        available = true,
        mode = ContractsMode.OBSERVE,
        localLeader = true,
        submissionRuntimeReady = false,
        submissionsEnabled = false,
        seasonMutationRuntimeReady = false,
        serverWeeklyBudgetMinor = 0L,
        views = views,
        journal = ContractSubmissionJournalSummary.unavailable(),
        seasonCatalog = null,
        seasonState = null,
        seasonMoneyJournal = SeasonMoneyJournalAudit.unavailable(),
        seasonTrophyJournal = SeasonTrophyJournalSummary.unavailable(),
        seasonDungeonRewardJournal = SeasonDungeonRewardJournalSummary.unavailable(),
        dungeonObservation = DungeonContractObservationSnapshot(false, emptyMap(), emptyMap()),
    )

private fun metricView(id: String): ResourceContractView =
    ResourceContractView(
        id = id,
        displayName = id,
        itemKey = "minecraft:stone",
        funding = "server_envelope",
        status = "open",
        windowStartsAt = 1_000L,
        windowEndsAt = 2_000L,
        payoutMinorPerUnit = 100L,
        budgetMinor = 10_000L,
        spentMinor = 0L,
        reservedMinor = 0L,
        targetQuantity = 100L,
        acceptedQuantity = 0L,
        reservedQuantity = 0L,
        remainingQuantity = 100L,
        contributors = 1,
    )

private class RecordingMetricsService : ArcMetricsService {
    val requestedBudgets = mutableListOf<Pair<String, Int>>()
    val scopes = mutableListOf<RecordingMetricsScope>()

    override fun open(ownerId: String): ArcMetricsScope = open(ownerId, 128)

    override fun open(ownerId: String, maxMetrics: Int): ArcMetricsScope {
        requestedBudgets += ownerId to maxMetrics
        return RecordingMetricsScope().also(scopes::add)
    }

    fun activeGaugeCount(): Int = scopes.filterNot { it.closed }.sumOf { it.gauges.size }

    fun activeContractPoints(views: List<ResourceContractView>): Int {
        val ids = views.mapTo(mutableSetOf(), ResourceContractView::id)
        return scopes.filterNot { it.closed }.sumOf { scope ->
            scope.gauges.keys.count { it.tags["contract"] in ids }
        }
    }

    fun activeGauge(name: String, tags: Map<String, String>): RecordingGauge =
        scopes.filterNot { it.closed }.flatMap { it.gauges.entries }
            .single { it.key.name == name && it.key.tags == tags.toSortedMap() }.value

    fun hasActiveGauge(name: String, tags: Map<String, String>): Boolean =
        scopes.filterNot { it.closed }.any { scope ->
            scope.gauges.keys.any { it.name == name && it.tags == tags.toSortedMap() }
        }

    fun hasAnyActiveContractGauge(contractId: String): Boolean =
        scopes.filterNot { it.closed }.any { scope ->
            scope.gauges.keys.any { it.tags["contract"] == contractId }
        }
}

private class RecordingMetricsScope : ArcMetricsScope {
    val gauges = linkedMapOf<RecordingMetricKey, RecordingGauge>()
    var lookups = 0
    var exhausted = false
    var closed = false
        private set

    override fun counter(name: String, description: String, tags: Map<String, String>): ArcMetricCounter =
        error("Contract metric snapshots publish gauges only")

    override fun gauge(name: String, description: String, tags: Map<String, String>): ArcMetricGauge {
        lookups++
        if (exhausted) return object : ArcMetricGauge {
            override fun set(value: Double) = Unit
            override fun value() = 0.0
        }
        return gauges.getOrPut(RecordingMetricKey(name, tags.toSortedMap())) { RecordingGauge() }
    }

    override fun timer(name: String, description: String, tags: Map<String, String>): ArcMetricTimer =
        error("Contract metric snapshots publish gauges only")

    override fun close() {
        closed = true
        gauges.clear()
    }
}

private data class RecordingMetricKey(val name: String, val tags: Map<String, String>)

private class RecordingGauge : ArcMetricGauge {
    private var currentValue = 0.0

    override fun set(value: Double) {
        currentValue = value
    }

    override fun value(): Double = currentValue
}
