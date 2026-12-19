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
        val denied = ContractsCommands(mockk()) { error("Denied paths must not read state") }
        val ordinary = mockk<Player> { every { isOnline } returns true }
        val op = mockk<Player> { every { isOnline } returns true }
        for (sender in listOf(ordinary, op, mockk<RemoteConsoleCommandSender>(), mockk<BlockCommandSender>())) {
            every { sender.hasPermission(any<String>()) } returns (sender !== ordinary)
            val messages = captureMessages(sender)
            denied.execute(sender, arrayOf("DeBuG"))
            denied.execute(sender, arrayOf("debug", "help"))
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
            consoleText.plain() shouldContain "journal_records=-"
            consoleText.plain() shouldContain "orders=-"
        }
    }
})

private fun captureMessages(sender: CommandSender): MutableList<Component> = mutableListOf<Component>().also { messages ->
    every { sender.sendMessage(capture<Component>(messages)) } just Runs
}

private fun List<Component>.plain() = joinToString("\n", transform = PlainTextComponentSerializer.plainText()::serialize)
