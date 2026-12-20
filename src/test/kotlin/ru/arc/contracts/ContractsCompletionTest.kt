package ru.arc.contracts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.command.BlockCommandSender
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.entity.Player

class ContractsCompletionTest : StringSpec({
    val commands = ContractsCommands(mockk())

    "unrecognised senders are offered only status" {
        val console = mockk<CommandSender>()
        commands.complete(console, arrayOf("")) shouldBe listOf("status")
        commands.complete(console, arrayOf("sta")) shouldBe listOf("status")
        commands.complete(console, arrayOf("donate", "")) shouldBe emptyList()
        commands.complete(console, arrayOf("launch", "")) shouldBe emptyList()
    }

    "player completions keep public actions and reject terminal or unknown branches" {
        val player = mockk<Player>(relaxed = true)
        commands.complete(player, arrayOf("OP")) shouldBe listOf("open")
        commands.complete(player, arrayOf("ha")) shouldBe listOf("hand")
        commands.complete(player, arrayOf("hand", "")) shouldBe emptyList()
        commands.complete(player, arrayOf("unknown", "")) shouldBe emptyList()
        commands.complete(player, arrayOf("status", "")) shouldBe emptyList()
        commands.complete(player, arrayOf("pass", "dungeon", "")) shouldBe emptyList()
    }

    "only local console can request or discover diagnostics even with all permissions" {
        val denied = ContractsCommands(mockk(), submission = { error("Denied paths must not read the journal") }) {
            error("Denied paths must not read state")
        }
        val ordinary = mockk<Player> { every { isOnline } returns true }
        val op = mockk<Player> { every { isOnline } returns true }
        for (sender in listOf(ordinary, op, mockk<RemoteConsoleCommandSender>(), mockk<BlockCommandSender>())) {
            every { sender.hasPermission(any<String>()) } returns (sender !== ordinary)
            val messages = captureMessages(sender)
            denied.execute(sender, arrayOf("DeBuG"))
            denied.execute(sender, arrayOf("debug", "help"))
            denied.execute(sender, arrayOf("debug", "arc-f7f4e3ec-6526-4217-b9fb-a621696604e9"))
            denied.execute(sender, arrayOf("AdMiN", "debug"))
            denied.execute(sender, arrayOf("help"))
            if (sender !== op) denied.execute(sender, arrayOf("admin"))
            messages.plain() shouldContain "Недостаточно прав"
            messages.plain().lowercase() shouldNotContain "debug"
            denied.complete(sender, arrayOf("deb")) shouldBe emptyList()
            denied.complete(sender, arrayOf("DEBUG", "")) shouldBe emptyList()
            denied.complete(sender, arrayOf("admin", "")) shouldBe emptyList()
            denied.complete(sender, arrayOf("admin")) shouldBe if (sender === op) listOf("admin") else emptyList()
        }
    }

    "local console looks up one receipt by its support number without listing the journal" {
        val console = mockk<ConsoleCommandSender>()
        val messages = captureMessages(console)
        val id = "arc-f7f4e3ec-6526-4217-b9fb-a621696604e9"
        val reads = mutableListOf<String>()
        val lookup = ContractsCommands(mockk(), submission = {
            reads += it
            submissionDebugLine(true, null)
        }) { error("A single lookup must not read the board") }
        for (invalid in listOf("help", "arc-", "arc-hello", "arc-\n", "arc-" + "0".repeat(93), id + "\n")) {
            lookup.execute(console, arrayOf("debug", invalid))
        }
        lookup.execute(console, arrayOf("debug", id, "extra"))
        reads shouldBe emptyList()
        messages.clear()
        lookup.execute(console, arrayOf("DeBuG", id))
        reads shouldBe listOf(id)
        messages.plain() shouldBe "ARCCONTRACTS_SUBMISSION lookup=not_cached"
        lookup.complete(console, arrayOf("debug", "arc-")) shouldBe emptyList()
        submissionDebugLine(false, null) shouldBe "ARCCONTRACTS_SUBMISSION lookup=unavailable"
    }

    "admin explains observation and console reads cached state including a suspended generation" {
        withContractsManager { _, _ ->
            every { anyConstructed<ContractSelectionRuntime>().start() } just Runs
            ContractsManager.init()
            ContractsManager.refreshReadModels()
            val console = mockk<ConsoleCommandSender>()
            val admin = mockk<Player> {
                every { isOnline } returns true
                every { hasPermission("arccontracts.admin") } returns true
            }
            val operatorText = captureMessages(admin)
            commands.execute(admin, arrayOf("AdMin"))
            operatorText.plain() shouldContain "Режим наблюдения"
            operatorText.plain() shouldContain "/arc contracts status"
            operatorText.plain() shouldNotContain "journal_records"
            val consoleText = captureMessages(console)
            commands.complete(console, arrayOf("")) shouldBe listOf("admin", "debug", "status")
            commands.complete(console, arrayOf("debug", "")) shouldBe emptyList()
            commands.execute(console, arrayOf("admin"))
            consoleText.plain() shouldBe operatorText.plain()
            consoleText.clear()
            repeat(2) { commands.execute(console, arrayOf("DebUG")) }
            consoleText.size shouldBe 2
            consoleText.plain() shouldContain "ARCCONTRACTS_DEBUG version="
            consoleText.plain() shouldContain "ready=true"
            consoleText.plain() shouldContain "mode=observe"
            consoleText.plain() shouldContain "redis_economy=plugin_unavailable"
            consoleText.plain() shouldContain "submissions=false"
            consoleText.plain() shouldContain "journal_records=0"
            consoleText.plain() shouldContain "manual_review=0"
            ContractsRuntime.suspendAdmission()
            consoleText.clear()
            commands.execute(console, arrayOf("admin"))
            consoleText.plain() shouldContain "Приём приостановлен"
            consoleText.plain() shouldNotContain "/arc contracts status"
            commands.execute(console, arrayOf("debug"))
            consoleText.plain() shouldContain "ready=false"
            consoleText.plain() shouldContain "last_refresh_age_s=-"
            consoleText.plain() shouldContain "redis_economy=-"
            consoleText.plain() shouldContain "journal_records=-"
            consoleText.plain() shouldContain "orders=-"
        }
    }

    "an enforce leader with no wallet keeps board and leaderboard reads but rejects even an existing quote" {
        withContractsManager(mode = ContractsMode.ENFORCE) { _, _ ->
            every { anyConstructed<ContractSelectionRuntime>().start() } just Runs
            ContractsManager.init()
            ContractsManager.refreshReadModels()
            val console = mockk<ConsoleCommandSender>()
            val messages = captureMessages(console)
            commands.execute(console, arrayOf("admin"))
            messages.plain() shouldContain "Выплаты пока недоступны"
            messages.plain() shouldContain "/arc contracts status"
            commands.execute(console, arrayOf("debug"))
            messages.plain() shouldContain "ready=true"
            messages.plain() shouldContain "leader=true"
            messages.plain() shouldContain "mode=enforce"
            messages.plain() shouldContain "redis_economy=plugin_unavailable"
            messages.plain() shouldContain "submissions=false"
            messages.plain() shouldContain "journal_available=true"
            ContractsManager.weeklyLeaderboard().get(5, java.util.concurrent.TimeUnit.SECONDS).entries.isEmpty() shouldBe true

            val id = java.util.UUID.randomUUID()
            val player = mockk<Player> { every { uniqueId } returns id }
            val quote = ContractSubmissionQuote("stone", 1, id.toString(), 1, 100, 0, System.currentTimeMillis())
            val offered = mockk<PreparedContractInventory>()
            ContractsManager.quote(player, "stone", 1) shouldBe null
            val outcome = ContractsManager.submit(player, quote, offeredInventory = offered).join()
            (outcome is ContractSubmissionOutcome.Unavailable) shouldBe true
            io.mockk.verify(exactly = 0) { player.inventory }
            io.mockk.coVerify(exactly = 0) { offered.removeExact(any()) }
            ContractsManager.journalSummary().totalRecords shouldBe 0
        }
    }
})

private fun captureMessages(sender: CommandSender): MutableList<Component> = mutableListOf<Component>().also { messages ->
    every { sender.sendMessage(capture<Component>(messages)) } just Runs
}

private fun List<Component>.plain() = joinToString("\n", transform = PlainTextComponentSerializer.plainText()::serialize)
