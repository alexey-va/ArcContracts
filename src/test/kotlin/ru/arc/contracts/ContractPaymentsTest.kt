package ru.arc.contracts

import dev.unnm3d.rediseconomy.api.RedisEconomyAPI
import dev.unnm3d.rediseconomy.currency.Currency
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.Called
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.bukkit.entity.Player
import org.bukkit.event.server.PluginDisableEvent
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.config.ConfigManager
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class ContractPaymentsTest : StringSpec({
    "an absent plugin is not linked and an enabled plugin missing the API fails closed" {
        val loader = MissingEconomyLoader(ContractPaymentsTest::class.java.classLoader)
        val prepare = Class.forName("ru.arc.contracts.RedisEconomyContractPaymentGatewayKt", true, loader)
            .getMethod("prepareContractPayments", PluginManager::class.java)
        val plugins = mockk<PluginManager>()
        every { plugins.isPluginEnabled("RedisEconomy") } returns false
        val absent = prepare.invoke(null, plugins) as ContractPayments
        absent.status shouldBe "plugin_unavailable"
        absent.gateway shouldBe null
        loader.attempts shouldBe 0

        every { plugins.isPluginEnabled("RedisEconomy") } returns true
        val incompatible = prepare.invoke(null, plugins) as ContractPayments
        incompatible.status shouldBe "api_incompatible"
        incompatible.gateway shouldBe null
        (loader.attempts > 0) shouldBe true
    }

    "each new generation prepares the wallet on the main thread and gates the existing read models" {
        mockkStatic(RedisEconomyAPI::class)
        try {
            val provider = mockk<RedisEconomyAPI>()
            val currency = mockk<Currency>()
            var api: RedisEconomyAPI? = null
            val ownerThread = Thread.currentThread()
            every { RedisEconomyAPI.getAPI() } answers {
                check(Thread.currentThread() === ownerThread)
                api
            }
            lateinit var economy: JavaPlugin
            withContractsManager(mode = ContractsMode.ENFORCE, beforeInstall = { paper ->
                economy = paper.createSimplePlugin("RedisEconomy")
            }) { _, redis ->
                every { anyConstructed<ContractSelectionRuntime>().start() } just Runs
                fun start(): ContractsCommandState {
                    ContractsRuntime.suspendAdmission()
                    CompletableFuture.runAsync {
                        ContractsModule.init()
                        ContractsManager.refreshReadModels()
                    }.get(5, TimeUnit.SECONDS)
                    ContractsManager.submissionsEnabled() shouldBe false
                    ContractsRuntime.readyAdmission()
                    ContractsManager.isAvailable() shouldBe true
                    ContractsManager.weeklyLeaderboard().get(5, TimeUnit.SECONDS).entries.isEmpty() shouldBe true
                    return ContractsManager.commandState()
                }
                fun reload(): ContractsCommandState {
                    ContractsRuntime.suspendAdmission()
                    ContractsManager.suspendAdmission()
                    ContractsModule.shutdown()
                    ContractsRuntime.install(ContractsRuntime.plugin, ContractsRuntime.host, redis, null, ConfigManager.empty())
                    return start()
                }
                start().paymentStatus shouldBe "api_unavailable"
                ContractsManager.submissionsEnabled() shouldBe false
                api = provider
                every { provider.defaultCurrency } throws IllegalStateException("Currency is loading")
                reload().paymentStatus shouldBe "api_unavailable"
                ContractsManager.submissionsEnabled() shouldBe false
                every { provider.defaultCurrency } returns currency
                val ready = reload()
                ready.paymentStatus shouldBe "ready"
                ready.submissions shouldBe true
                val plugins = economy.server.pluginManager
                plugins.registerEvents(ContractsRuntime.PaymentListener, ContractsRuntime.plugin)
                plugins.callEvent(PluginDisableEvent(ContractsRuntime.plugin))
                ContractsManager.submissionsEnabled() shouldBe true
                val id = UUID.randomUUID()
                val player = mockk<Player> { every { uniqueId } returns id }
                val quote = ContractSubmissionQuote("stone", 1, id.toString(), 1, 100, 0, System.currentTimeMillis())
                val offered = mockk<PreparedContractInventory>()
                // The old API can still be resolved while disable listeners run.
                plugins.callEvent(PluginDisableEvent(economy))
                val disabled = ContractsManager.commandState()
                disabled.paymentStatus shouldBe "plugin_unavailable"
                disabled.submissions shouldBe false
                disabled.ready shouldBe true
                ContractsManager.quote(player, "stone", 1) shouldBe null
                val result = ContractsManager.submit(player, quote, offeredInventory = offered).join()
                (result is ContractSubmissionOutcome.Unavailable) shouldBe true
                verify { offered wasNot Called }
                verify(exactly = 0) { player.inventory }
                ContractsManager.weeklyLeaderboard().get(5, TimeUnit.SECONDS).entries.isEmpty() shouldBe true
                plugins.disablePlugin(economy)
                val unavailable = reload()
                unavailable.paymentStatus shouldBe "plugin_unavailable"
                unavailable.submissions shouldBe false
                verify(exactly = 3) { RedisEconomyAPI.getAPI() }
                verify(exactly = 2) { provider.defaultCurrency }
                verify { currency wasNot Called }
            }
        } finally {
            unmockkStatic(RedisEconomyAPI::class)
        }
    }

    "a ready provider cannot authorize an observing leader or an enforcing replica" {
        mockkStatic(RedisEconomyAPI::class)
        try {
            val provider = mockk<RedisEconomyAPI>()
            every { provider.defaultCurrency } returns mockk<Currency>()
            every { RedisEconomyAPI.getAPI() } returns provider
            for ((mode, leader) in listOf(ContractsMode.OBSERVE to "test-server", ContractsMode.ENFORCE to "spawn")) {
                withContractsManager(leader, mode, beforeInstall = { it.createSimplePlugin("RedisEconomy") }) { _, _ ->
                    every { anyConstructed<ContractSelectionRuntime>().start() } just Runs
                    ContractsManager.init()
                    val state = ContractsManager.commandState()
                    state.paymentStatus shouldBe "ready"
                    state.ready shouldBe true
                    state.submissions shouldBe false
                }
            }
        } finally {
            unmockkStatic(RedisEconomyAPI::class)
        }
    }
})

/** Re-load the actual bootstrap and adapter without the optional API present on the test classpath. */
private class MissingEconomyLoader(private val source: ClassLoader) : ClassLoader(source) {
    var attempts = 0

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (name.startsWith("dev.unnm3d.rediseconomy.")) {
            attempts++
            throw ClassNotFoundException(name)
        }
        if (!name.startsWith("ru.arc.contracts.RedisEconomyContractPaymentGateway")) return super.loadClass(name, resolve)
        synchronized(getClassLoadingLock(name)) {
            val loaded = findLoadedClass(name) ?: run {
                val bytes = source.getResourceAsStream(name.replace('.', '/') + ".class")?.use { it.readBytes() }
                    ?: throw ClassNotFoundException(name)
                defineClass(name, bytes, 0, bytes.size)
            }
            if (resolve) resolveClass(loaded)
            return loaded
        }
    }
}
