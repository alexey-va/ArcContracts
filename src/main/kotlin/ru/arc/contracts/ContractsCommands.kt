package ru.arc.contracts

import net.kyori.adventure.text.Component
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.entity.Player
import org.bukkit.plugin.ServicesManager
import ru.arc.contracts.api.ArcContractsDungeonLaunch
import ru.arc.core.Tasks
import ru.arc.observability.StructuredDebugLine
import ru.arc.util.TextUtils
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** The domain portion of `/arc contracts`; root command metadata stays in ARC. */
internal class ContractsCommands(
    private val services: ServicesManager,
    private val submission: (String) -> String = ContractsManager::submissionDebug,
    private val snapshot: () -> ContractsCommandState = ContractsManager::commandState,
) {
    fun execute(sender: CommandSender, args: Array<String>) {
        val action = args.firstOrNull()?.lowercase() ?: if (sender is Player) "open" else "status"
        when (action) {
            "debug" -> {
                if (!localConsole(sender)) return denied(sender)
                val line = when {
                    args.size == 1 -> snapshot().debugLine()
                    args.size == 2 && SUPPORT_NUMBER.matches(args[1]) -> submission(args[1])
                    else -> "/arc contracts debug [arc-<uuid>]"
                }
                sender.sendMessage(Component.text(line))
            }
            "admin" -> {
                if (!canAdmin(sender)) return denied(sender)
                if (args.size != 1) return sender.sendMessage(Component.text("/arc contracts admin"))
                showAdmin(sender, snapshot())
            }
            "status", "list" -> showBoard(sender)
            "open", "menu", "меню" -> openBoard(sender) {
                NpcContractsGui.openList(it, args.getOrNull(1)?.trim()?.lowercase() ?: "all")
            }
            "hand", "рука" -> openBoard(sender, NpcContractsGui::openHand)
            "inventory", "инвентарь" -> openBoard(sender, NpcContractsGui::openInventoryOffers)
            "donate", "вклад" -> donateCash(sender, args)
            "pass", "пропуск" -> buyPass(sender, args)
            "launch", "экспедиция" -> launchDungeon(sender, args)
            "trophy", "трофей" -> submitTrophy(sender, args)
            else -> sendUsage(sender)
        }
    }

    fun complete(sender: CommandSender, args: Array<String>): List<String> = when (args.size) {
        1 -> buildList {
            add("status")
            if (sender is Player) addAll(listOf("open", "hand", "inventory", "donate", "pass", "launch", "trophy"))
            if (canAdmin(sender)) add("admin")
            if (localConsole(sender)) add("debug")
        }.matching(args[0])
        2 -> if (sender !is Player) emptyList() else when (args[0].lowercase()) {
            "donate", "вклад" -> ContractsManager.seasonProjectStageIds().matching(args[1])
            "pass", "пропуск", "launch", "экспедиция" -> ContractsManager.seasonDungeonContractIds().matching(args[1])
            else -> emptyList()
        }
        else -> emptyList()
    }

    private fun localConsole(sender: CommandSender) = sender is ConsoleCommandSender && sender !is RemoteConsoleCommandSender

    private fun canAdmin(sender: CommandSender) = localConsole(sender) ||
        (sender is Player && sender.isOnline && sender.hasPermission("arccontracts.admin"))

    private fun denied(sender: CommandSender) = sender.sendMessage(TextUtils.mm("<red>Недостаточно прав."))

    private fun showAdmin(sender: CommandSender, state: ContractsCommandState) {
        val status = when {
            !state.admission -> "Приём приостановлен."
            state.mode == ContractsMode.DISABLED || state.enabled == false -> "Контракты отключены."
            !state.ready -> "Доска пока недоступна."
            state.submissions -> "Сдача открыта."
            state.mode == ContractsMode.OBSERVE -> "Режим наблюдения. Сдача закрыта."
            state.leader == true && state.paymentStatus != "ready" -> "Выплаты пока недоступны."
            else -> "Здесь доступен только просмотр."
        }
        sender.sendMessage(TextUtils.mm("<gold>Контракты <dark_gray>· <white>$status"))
        if (!state.ready) return
        sender.sendMessage(TextUtils.mm("<gray>Заказов на доске <white>${state.orders}"))
        if (state.manualReview == null) sender.sendMessage(TextUtils.mm("<yellow>Журнал сдачи недоступен."))
        else if (state.manualReview > 0) sender.sendMessage(TextUtils.mm("<yellow>Требуют проверки <white>${state.manualReview}"))
        sender.sendMessage(TextUtils.mm("<aqua>/arc contracts status <gray>— заказы и сроки"))
    }

    private inline fun openBoard(sender: CommandSender, open: (Player) -> Unit) {
        val player = sender as? Player
        if (player == null) {
            sender.sendMessage(TextUtils.mm("<red>Открыть книгу заказов может только игрок."))
            return
        }
        open(player)
    }

    private fun showBoard(sender: CommandSender) {
        val views = ContractsManager.currentViews()
        sender.sendMessage(ContractsRuntime.host.commandText("contracts.header", "<gold>═══ Доска контрактов ═══"))
        if (views.isEmpty()) {
            sender.sendMessage(
                ContractsRuntime.host.commandText(
                    "contracts.calibration",
                    "<gray>Идёт калибровка экономики. Первые ресурсные заказы появятся после чистого периода наблюдений.",
                ),
            )
            val weeklyBudget = ContractsManager.serverWeeklyBudgetMinor()
            sender.sendMessage(
                TextUtils.mm("<dark_gray>Недельный бюджет: <gray>${formatContractMoney(weeklyBudget)}<white>💰</white>"),
            )
            return
        }
        views.forEach { view ->
            sender.sendMessage(
                TextUtils.mm(
                    "<yellow>${escape(view.displayName)} <dark_gray>[${status(view.status)}]\n" +
                        "<gray>  ${view.itemKey}: <white>${view.remainingQuantity}/${view.targetQuantity}" +
                        " <gray>· <green>${formatContractMoney(view.payoutMinorPerUnit)}<white>💰</white><gray>/шт." +
                        " <gray>· до <white>${formatTime(view.windowEndsAt)}",
                ),
            )
        }
        if (!ContractsManager.submissionsEnabled()) {
            sender.sendMessage(
                ContractsRuntime.host.commandText(
                    "contracts.observe-only",
                    "<yellow>Сдача предметов пока выключена: режим калибровки.",
                ),
            )
        }
    }

    private fun donateCash(sender: CommandSender, args: Array<String>) {
        val player = requireSeasonPlayer(sender) ?: return
        val stageId = args.getOrNull(1)?.trim()?.lowercase()
        val amountMinor = args.getOrNull(2)?.let(::parseMoneyMinor)
        if (stageId == null || amountMinor == null) {
            sendUsage(sender)
            return
        }
        player.sendMessage(TextUtils.mm("<gray>Фиксирую денежный вклад в общий проект…"))
        ContractsManager.submitSeasonMoney(player.uniqueId, SeasonMoneyActionRequest.ProjectCash(stageId, amountMinor))
            .whenComplete { outcome, failure ->
                syncReply(player) {
                    if (failure != null || outcome == null) seasonFailure() else renderSeasonMoneyOutcome(outcome)
                }
            }
    }

    private fun buyPass(sender: CommandSender, args: Array<String>) {
        val player = requireSeasonPlayer(sender) ?: return
        val dungeonId = args.getOrNull(1)?.trim()?.lowercase()
        if (dungeonId == null) {
            sendUsage(sender)
            return
        }
        player.sendMessage(TextUtils.mm("<gray>Проверяю доступ и оплачиваю одноразовый вход…"))
        ContractsManager.submitSeasonMoney(player.uniqueId, SeasonMoneyActionRequest.DungeonAdmission(dungeonId))
            .whenComplete { outcome, failure ->
                syncReply(player) {
                    if (failure != null || outcome == null) seasonFailure() else renderSeasonMoneyOutcome(outcome)
                }
            }
    }

    private fun submitTrophy(sender: CommandSender, args: Array<String>) {
        val player = requireSeasonPlayer(sender, trophy = true) ?: return
        val quantity = args.getOrNull(1)?.toIntOrNull()
        val itemKey = PaperSeasonTrophyItems.identity(player.inventory.itemInMainHand)
        val stageId = ContractsManager.seasonCompletionStageId()
        if (quantity == null || quantity <= 0 || itemKey == null || stageId == null) {
            player.sendMessage(TextUtils.mm("<yellow>Возьми связанный трофей в основную руку и укажи количество."))
            return
        }
        player.sendMessage(TextUtils.mm("<gray>Передаю точные связанные трофеи в музей…"))
        ContractsManager.submitSeasonTrophy(player.uniqueId, stageId, itemKey, quantity)
            .whenComplete { outcome, failure ->
                syncReply(player) {
                    if (failure != null || outcome == null) seasonFailure() else renderTrophyOutcome(outcome)
                }
            }
    }

    private fun launchDungeon(sender: CommandSender, args: Array<String>) {
        val player = requireSeasonPlayer(sender) ?: return
        val dungeonId = args.getOrNull(1)?.trim()?.lowercase()
        val blueprintWorld = dungeonId?.let(ContractsManager::seasonDungeonBlueprintWorld)
        val launch = services.load(ArcContractsDungeonLaunch::class.java)
        if (dungeonId == null || blueprintWorld == null || launch == null || !launch.canLaunch(player, blueprintWorld)) {
            player.sendMessage(TextUtils.mm("<yellow>Этот сезонный данж сейчас недоступен для запуска."))
            return
        }
        val participants = launch.localParticipants(player.uniqueId)
        if (participants == null) {
            player.sendMessage(TextUtils.mm("<yellow>Экспедицию запускает лидер пати."))
            return
        }
        player.sendMessage(TextUtils.mm("<gray>Проверяю одноразовые пропуски участников…"))
        ContractsManager.prepareSeasonDungeonLaunch(dungeonId, participants).whenComplete { outcome, failure ->
            Tasks.scheduler.runSync(
                Runnable {
                    if (!player.isOnline) {
                        if (outcome is SeasonDungeonLaunchPreparationOutcome.Ready) {
                            ContractsManager.cancelSeasonDungeonLaunch(outcome.reservation.token.tokenId)
                        }
                        return@Runnable
                    }
                    if (failure != null || outcome !is SeasonDungeonLaunchPreparationOutcome.Ready) {
                        val message = if (outcome is SeasonDungeonLaunchPreparationOutcome.Rejected) {
                            "<yellow>Экспедиция не запущена: <gray>${escape(outcome.code)}"
                        } else {
                            "<red>Запуск экспедиции сейчас недоступен."
                        }
                        player.sendMessage(TextUtils.mm(message))
                        return@Runnable
                    }
                    try {
                        if (!launch.canLaunch(player, blueprintWorld)) {
                            ContractsManager.cancelSeasonDungeonLaunch(outcome.reservation.token.tokenId)
                            player.sendMessage(TextUtils.mm("<yellow>Данж перестал быть доступен; пропуски освобождены."))
                            return@Runnable
                        }
                        launch.launch(player, blueprintWorld)
                    } catch (_: Throwable) {
                        ContractsManager.cancelSeasonDungeonLaunch(outcome.reservation.token.tokenId)
                        player.sendMessage(TextUtils.mm("<red>EliteMobs не принял запуск; пропуски освобождаются."))
                    }
                },
            )
        }
    }

    private fun requireSeasonPlayer(sender: CommandSender, trophy: Boolean = false): Player? {
        val player = sender as? Player
        if (player == null) {
            sender.sendMessage(TextUtils.mm("<red>Это действие доступно только игроку."))
            return null
        }
        val enabled = if (trophy) ContractsManager.seasonTrophyEnabled() else ContractsManager.seasonMoneyEnabled()
        if (!enabled) {
            player.sendMessage(TextUtils.mm("<yellow>Сезонные операции пока выключены: идёт безопасная калибровка."))
            return null
        }
        return player
    }

    private fun syncReply(player: Player, message: () -> Component) {
        Tasks.scheduler.runSync(Runnable { if (player.isOnline) player.sendMessage(message()) })
    }

    private fun renderSeasonMoneyOutcome(outcome: SeasonMoneyActionOutcome): Component =
        TextUtils.mm(
            when (outcome) {
                is SeasonMoneyActionOutcome.Committed ->
                    "<green>Операция учтена: <white>${formatContractMoney(outcome.receipt.amountMinor)}<white>💰</white>"
                is SeasonMoneyActionOutcome.Duplicate -> "<yellow>Эта операция уже учтена; повторного списания не было."
                is SeasonMoneyActionOutcome.Rejected -> "<yellow>Операция отклонена: <gray>${seasonRejection(outcome.reason)}"
                is SeasonMoneyActionOutcome.Cancelled -> "<yellow>Списание не выполнено; баланс не изменился."
                is SeasonMoneyActionOutcome.ManualReview -> seasonFailureText()
                is SeasonMoneyActionOutcome.Unavailable -> "<red>Сезонный сервис сейчас недоступен; деньги не списывались."
            },
        )

    private fun renderTrophyOutcome(outcome: SeasonTrophyContributionOutcome): Component =
        TextUtils.mm(
            when (outcome) {
                is SeasonTrophyContributionOutcome.Committed -> "<green>Музей принял <white>${outcome.receipt.quantity}</white> троф."
                is SeasonTrophyContributionOutcome.Duplicate -> "<yellow>Этот вклад уже учтён; трофеи повторно не снимались."
                is SeasonTrophyContributionOutcome.Rejected -> "<yellow>Трофеи не приняты: <gray>${trophyRejection(outcome.reason)}"
                is SeasonTrophyContributionOutcome.Cancelled -> "<yellow>Инвентарь изменился; трофеи не сняты."
                is SeasonTrophyContributionOutcome.ManualReview -> seasonFailureText()
                is SeasonTrophyContributionOutcome.Unavailable -> "<red>Музей сейчас недоступен; трофеи не сняты."
            },
        )

    private fun seasonFailure() = TextUtils.mm(seasonFailureText())

    private fun seasonFailureText() =
        "<red>Операция остановлена для проверки. <gray>Не повторяй её до разбора администратором."

    private fun seasonRejection(reason: SeasonMoneyRejection): String = reason.label.replace('_', ' ')

    private fun trophyRejection(reason: SeasonTrophyContributionRejection): String = reason.label.replace('_', ' ')

    private fun sendUsage(sender: CommandSender) {
        sender.sendMessage(
            TextUtils.mm("<gray>/arc contracts [open|hand|inventory|status]\n" +
                "  /arc contracts donate <этап> <сумма>\n" +
                "  /arc contracts [pass|launch] <данж>\n" +
                "  /arc contracts trophy <количество>"),
        )
    }

    private fun parseMoneyMinor(raw: String): Long? =
        runCatching {
            BigDecimal(raw.replace(',', '.')).setScale(2, RoundingMode.UNNECESSARY)
                .movePointRight(2).longValueExact().takeIf { it > 0L }
        }.getOrNull()

    private fun formatTime(timestamp: Long): String = TIME_FORMAT.format(Instant.ofEpochMilli(timestamp))

    private fun escape(value: String): String = value.replace("<", "‹").replace(">", "›")

    private fun status(value: String): String = when (value) {
        "open" -> "открыт"
        "paused" -> "на паузе"
        "completed" -> "выполнен"
        "expired" -> "завершён"
        else -> "неизвестно"
    }

    private fun List<String>.matching(prefix: String): List<String> =
        filter { it.startsWith(prefix, ignoreCase = true) }.sorted()

    private companion object {
        val SUPPORT_NUMBER = Regex("arc-[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
        val TIME_FORMAT =
            DateTimeFormatter.ofPattern("dd.MM HH:mm 'МСК'", java.util.Locale.forLanguageTag("ru-RU"))
                .withZone(ZoneId.of("Europe/Moscow"))
    }
}

/** A cache miss is not proof that the player was never paid. Never print items or raw provider data. */
internal fun submissionDebugLine(available: Boolean, record: ContractSubmissionJournalRecord?): String {
    val line = StructuredDebugLine("ARCCONTRACTS_SUBMISSION")
    if (!available) return line.line("lookup" to "unavailable")
    if (record == null) return line.line("lookup" to "not_cached")
    val before = record.providerBalanceBeforeMinor
    val after = record.providerBalanceAfterMinor
    val balance = when {
        record.paymentStartedAt == null -> "not_started"
        before == null || after == null -> "unknown"
        before == after -> "unchanged"
        runCatching { Math.addExact(before, record.payoutMinor) }.getOrNull() == after -> "exact"
        else -> "other"
    }
    return line.line(
        "lookup" to "cached", "status" to record.status.label, "revision" to record.revision,
        "from" to record.reviewFromStatus?.label, "reason" to record.reviewReason?.label,
        "provider" to (record.paymentFailureCode ?: record.reviewEvidence)
            ?.takeIf(ContractSubmissionJournalEngine.PROVIDER_CODE::matches),
        "quantity" to record.acceptedQuantity, "payout_minor" to record.payoutMinor,
        "balance_delta" to balance, "payment_confirmed" to (record.paidAt != null),
        "commit_confirmed" to (record.contractCommittedAt != null), "refund_confirmed" to (record.refundedAt != null),
    )
}

internal class ContractsCommandState(
    val version: String,
    val admission: Boolean,
    val ready: Boolean,
    val enabled: Boolean?,
    val mode: ContractsMode?,
    val leader: Boolean?,
    val redis: Boolean,
    val paymentStatus: String?,
    val submissions: Boolean,
    val orders: Int?,
    val inFlight: Int,
    val refreshing: Boolean,
    val lastRefreshAgeSeconds: Long?,
    val auditFailed: Boolean,
    val manualReview: Int?,
    val journalRecords: Int?,
    val paymentStarted: Int?,
    val capacityRemaining: Int?,
    val oldestAttentionSeconds: Long?,
    private val bubbles: DeskBubbleStatus = DeskBubbleStatus("inactive"),
) {
    fun debugLine(): String = StructuredDebugLine("ARCCONTRACTS_DEBUG").line(
        "version" to version, "ready" to ready, "admission" to admission, "enabled" to enabled,
        "mode" to mode?.label, "leader" to leader, "redis" to redis, "redis_economy" to paymentStatus, "submissions" to submissions,
        "orders" to orders, "submissions_in_flight" to inFlight, "refreshing" to refreshing,
        "last_refresh_age_s" to lastRefreshAgeSeconds, "journal_available" to (journalRecords != null),
        "audit_failed" to auditFailed, "journal_records" to journalRecords, "payment_started" to paymentStarted,
        "manual_review" to manualReview, "journal_capacity_left" to capacityRemaining,
        "oldest_attention_s" to oldestAttentionSeconds,
        "bubbles" to bubbles.state, "bubble_desks" to bubbles.desks, "bubble_groups" to bubbles.groups,
        "bubble_icons" to bubbles.icons, "bubble_viewers" to bubbles.viewers,
        "desk_outlines" to bubbles.outlines,
    )
}
