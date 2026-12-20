package ru.arc.contracts

import com.google.gson.Gson
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.server.PluginDisableEvent
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.contracts.api.ArcContractsHostConfiguration
import ru.arc.logging.ArcLogging
import ru.arc.logging.LoggingConfigSource
import ru.arc.logging.LoggingModuleConfig
import ru.arc.logging.paper.PaperLoggingPlatform
import ru.arc.config.Config
import ru.arc.config.ConfigManager
import ru.arc.core.BoundedAsyncExecutor
import java.util.concurrent.CompletableFuture
import ru.arc.paper.api.ArcMetricsScope
import ru.arc.paper.api.ArcMetricsService
import ru.arc.paper.api.ArcMetricGauge
import ru.arc.paper.api.ArcTelemetryProvider
import ru.arc.metrics.core.MetricPoint
import ru.arc.paper.metrics.PaperArcMetrics
import ru.arc.paper.redis.PaperRedisClient
import java.util.UUID

/** Plugin-local bindings supplied by the owning Paper runtime. */
internal object ContractsRuntime {
    lateinit var plugin: JavaPlugin
        private set
    lateinit var host: ArcContractsHostConfiguration
        private set
    val gson: Gson = Gson()
    var redis: PaperRedisClient? = null
        private set
    @Volatile var payments: ContractPayments? = null
        private set

    object PaymentListener : Listener {
        @EventHandler(priority = EventPriority.LOWEST)
        fun onDisable(event: PluginDisableEvent) {
            if (event.plugin.name == "RedisEconomy" && payments != null) {
                // Stop new submissions immediately. Only a new preparation can bind a provider again.
                payments = ContractPayments("plugin_unavailable")
            }
        }
    }

    private val metricSnapshotPublisher = ContractMetricSnapshotPublisher()
    private var worker: BoundedAsyncExecutor? = null
    @Volatile private var admissionReady = true // Offline/domain fixtures do not install a plugin worker.
    fun installWorker(executor: BoundedAsyncExecutor) { worker = executor; admissionReady = false }
    fun suspendAdmission() { admissionReady = false }
    fun readyAdmission() { admissionReady = true }
    fun isAdmissionReady(): Boolean = admissionReady
    fun <T> background(operation: () -> T): CompletableFuture<T> =
        worker?.submit(operation) ?: CompletableFuture.failedFuture(IllegalStateException("Contract worker is unavailable"))

    private var capturedDataPath: java.nio.file.Path? = null
    private var capturedServerName: String? = null
    val legacyDataPath get() = capturedDataPath ?: host.legacyDataPath()
    val serverName get() = capturedServerName ?: host.serverName()

    fun install(
        plugin: JavaPlugin,
        host: ArcContractsHostConfiguration,
        redis: PaperRedisClient?,
        metricsService: ArcMetricsService?,
        logging: Config,
    ) {
        this.plugin = plugin
        admissionReady = worker == null
        this.host = host
        capturedDataPath = host.legacyDataPath()
        capturedServerName = host.serverName()
        this.redis = redis
        payments = prepareContractPayments(plugin.server.pluginManager)
        metricSnapshotPublisher.attach(metricsService)
        val loggingConfig = LoggingModuleConfig(logging)
        ArcLogging.install(
            platform = PaperLoggingPlatform("ArcContracts", "ArcContracts"),
            configSource = object : LoggingConfigSource {
                override fun config() = logging

                override fun configVersion(): Int = ConfigManager.getVersion()
            },
        )
        ArcLogging.setLogLevel(loggingConfig.level)
    }

    fun replaceRedis(redis: PaperRedisClient?) {
        this.redis = redis
    }

    fun replaceHost(host: ArcContractsHostConfiguration) {
        this.host = host
    }

    /** Clears bounded owner meters so removed contract-ID series do not survive a config reload. */
    fun refreshMetrics(nextService: ArcMetricsService?) {
        metricSnapshotPublisher.attach(nextService)
    }

    fun telemetry(): ArcTelemetryProvider? =
        plugin.server.servicesManager.load(ArcTelemetryProvider::class.java)

    fun publishMetrics(snapshot: () -> List<MetricPoint>) = metricSnapshotPublisher.publish(snapshot)

    fun recordDungeonStarted(playerId: UUID, world: String, runId: String, participants: Int, instanceWorld: String?) {
        telemetry()?.recordActivity(
            playerId,
            "dungeons",
            "dungeon.started",
            world,
            runId,
            mapOf("participants" to participants.toString()) +
                (instanceWorld?.let { mapOf("instanceWorld" to it) } ?: emptyMap()),
        )
    }

    fun recordDungeonFinished(playerId: UUID, world: String, runId: String, outcome: String, instanceWorld: String?) {
        telemetry()?.recordActivity(
            playerId,
            "dungeons",
            "dungeon.finished",
            world,
            runId,
            mapOf("outcome" to outcome) +
                (instanceWorld?.let { mapOf("instanceWorld" to it) } ?: emptyMap()),
        )
    }

    fun recordDungeonCompleted(playerId: UUID, runId: String) {
        val provider = telemetry() ?: return
        provider.recordActivity(
            playerId,
            "arc",
            "mechanic.outcome",
            "dungeon_complete",
            null,
            mapOf("entry" to "gameplay", "feature" to "dungeons"),
        )
        provider.record(
            playerId = playerId,
            source = "arccontracts",
            feature = "dungeons",
            outcome = "dungeon_complete",
            action = null,
            operationId = runId,
        )
    }

    fun logInfo(message: String) {
        ArcLogging.info(message)
    }

    fun info(pattern: String, vararg arguments: Any?) {
        ArcLogging.info(pattern, *arguments)
    }

    fun logWarning(message: String, failure: Throwable? = null) {
        if (failure == null) ArcLogging.warn(message) else ArcLogging.warn(message, failure)
    }

    fun logSevere(message: String, failure: Throwable? = null) {
        if (failure == null) ArcLogging.error(message) else ArcLogging.error(message, failure)
    }

    fun logError(pattern: String, vararg arguments: Any?) {
        ArcLogging.error(pattern, *arguments)
    }

    fun close() {
        suspendAdmission()
        worker = null
        metricSnapshotPublisher.close()
        redis = null
        payments = null
    }
}

/**
 * Serializes gauge publication, scope replacement, reload and close. The
 * maximum configured snapshot is bounded at 1202; the 2048 budget and
 * its arithmetic are documented in README. Changed key sets close the
 * previous scope, removing stale status and deleted-contract series before
 * publishing the new snapshot.
 */
internal class ContractMetricSnapshotPublisher {
    private val lock = Any()
    private var service: ArcMetricsService? = null
    private var scope: ArcMetricsScope? = null
    private var gauges = emptyList<RegisteredGauge>()
    private var uncachedScope = false

    fun attach(nextService: ArcMetricsService?) = synchronized(lock) {
        service = nextService
        replaceScope()
    }

    private fun replaceScope() {
        scope?.close()
        scope = service?.open(OWNER_ID, MAX_METRICS)
        gauges = emptyList()
        uncachedScope = false
    }

    fun publish(snapshot: () -> List<MetricPoint>) {
        val source = synchronized(lock) { scope } ?: return
        val points = snapshot()
        synchronized(lock) {
            if (source !== scope) return // Reload retired this snapshot while it was being calculated.
            // A replica can temporarily see several catalogs. Preserve provider admission order
            // without retaining an unbounded set of keys. Retire that scope on the next snapshot.
            if (uncachedScope || (points.size > MAX_METRICS && gauges.isNotEmpty())) replaceScope()
            if (points.size > MAX_METRICS) {
                uncachedScope = true
                val current = scope ?: return
                points.forEach { point ->
                    current.gauge(point.name, point.description, java.util.Map.copyOf(point.tags)).set(point.value)
                }
                return
            }
            if (points.size != gauges.size || points.indices.any { !gauges[it].key.matches(points[it]) }) {
                val keys = points.map { MetricKey(it.name, java.util.Map.copyOf(it.tags)) }
                val previous = gauges.associateBy { it.key }
                if (previous.isNotEmpty() && previous.keys != keys.toSet()) {
                    replaceScope()
                    gauges = keys.map(::RegisteredGauge)
                } else gauges = keys.map { previous[it] ?: RegisteredGauge(it) }
            }
            val current = scope ?: return
            points.forEachIndexed { index, point ->
                val gauge = gauges[index]
                val handle = gauge.confirmed ?: current.gauge(point.name, point.description, gauge.key.tags)
                handle.set(point.value)
                // Inert handles also read zero. Retry registration until acceptance is observable.
                if (gauge.confirmed == null && point.value != 0.0 && handle.value() == point.value) {
                    gauge.confirmed = handle
                }
            }
        }
    }

    fun close() = attach(null)

    private class RegisteredGauge(val key: MetricKey) {
        var confirmed: ArcMetricGauge? = null
    }

    private data class MetricKey(val name: String, val tags: Map<String, String>) {
        fun matches(point: MetricPoint) = name == point.name && point.tags == tags
    }

    private companion object {
        const val OWNER_ID = "arc-contracts"
        const val MAX_METRICS = 2048
    }
}
