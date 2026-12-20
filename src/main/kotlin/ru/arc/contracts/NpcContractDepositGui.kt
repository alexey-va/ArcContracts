package ru.arc.contracts

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.inventory.ItemStack
import ru.arc.config.ConfigManager
import ru.arc.contracts.PaperContractItems.matchingOrders
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import ru.arc.menu.MenuElementId
import ru.arc.paper.menu.PaperCloudStorageButton
import ru.arc.paper.menu.PaperCloudStorageContent
import ru.arc.paper.menu.PaperCloudStorageSession
import ru.arc.paper.menu.PaperMenuItemRenderContext
import ru.arc.paper.player.PaperOfflinePlayerData
import ru.arc.util.TextUtils
import java.util.UUID

/** Common NPC desk: native cloud-chest input, explicit sale, durable contract escrow. */
object NpcContractDepositGui : Listener {
    private val sessions = mutableMapOf<UUID, Desk>()
    private val processing = mutableSetOf<UUID>()
    private var tasks: LifecycleTaskScope? = null
    private lateinit var config: ru.arc.config.Config
    private class Desk(val player: Player, val group: String, val storage: ContractDeskStorage, val rows: Int) {
        lateinit var session: PaperCloudStorageSession
        val menu = ContractsMenuSchema.CONTRACT_DESKS.getValue(rows)
        var page = 0
        var result: SaleResult? = null
        var weeklyTop: ContractWeeklyLeaderboardGui.Loaded? = null
        var topLoading = false
        var topFailed = false
    }
    private data class SaleResult(
        val quantity: Long,
        val payout: Long,
        val items: Map<Component, Int>,
        val remaining: List<ItemStack?>,
        val review: Boolean,
        val rejection: Component?,
    )
    fun start(
        configuration: ru.arc.config.Config = ConfigManager.of(ContractsRuntime.legacyDataPath, "guis/contracts.yml"),
        offlinePlayers: PaperOfflinePlayerData = PaperOfflinePlayerData.capture(Bukkit.getServer()),
    ) {
        config = configuration
        tasks = LifecycleTaskScope()
        ContractWeeklyLeaderboardGui.start(configuration, offlinePlayers)
        Bukkit.getPluginManager().registerEvents(this, ContractsRuntime.plugin)
        tasks?.runTimer(100, 100) { sessions.values.toList().forEach { render(it); refreshTop(it) } }
    }
    fun shutdown() {
        ContractWeeklyLeaderboardGui.shutdown()
        sessions.values.toList().forEach { it.session.close() }
        tasks?.close()
        tasks = null
        HandlerList.unregisterAll(this)
        sessions.clear()
        processing.clear()
    }
    fun open(player: Player, group: String, requestedPage: Int = 0) {
        if (!ContractOriginGate.canSubmit(player, group)) return
        if (player.uniqueId in processing) { feedback(player, "processing", "<#ff9f0f>Принимаем товары…"); return }
        sessions[player.uniqueId]?.takeIf { it.group == group && it.session.isOpen }?.let { render(it); return }
        val orders = views(player, group)
        val geometry = ContractDeskLayout.calculate(orders.size)
        val storage = ContractDeskStorage(player, group, { offered -> matchingOrders(offered, views(player, group)).isNotEmpty() })
        val desk = Desk(player, group, storage, geometry.rows).apply { page = requestedPage }
        ContractsMenus.closeDialog(player)
        desk.session = ContractsMenus.openStorage(player, desk.menu, ContractsMenuSchema.CONTRACT_DEPOSIT, storage,
            PaperCloudStorageContent(
                title = TextUtils.mm(config.string("boards.$group.desk-title", "<#20252b>Заказы")),
                background = ContractsMenus.background(desk.menu),
                buttons = mapOf(
                    MenuElementId.of("sell") to PaperCloudStorageButton(sellButton(desk, orders, geometry.pageCount)) { sell(desk) },
                    MenuElementId.of("previous") to PaperCloudStorageButton(ContractsMenus.item(desk.menu, "previous")) { turnPage(desk, -1) },
                    MenuElementId.of("next") to PaperCloudStorageButton(ContractsMenus.item(desk.menu, "next")) { turnPage(desk, 1) },
                    MenuElementId.of("weekly-top") to PaperCloudStorageButton(ContractsMenus.item(desk.menu, "weekly-top")) {
                        if (desk.storage.pending) feedback(player, "processing", "<#ff9f0f>Принимаем товары…")
                        else {
                            desk.session.close()
                            ContractWeeklyLeaderboardGui.open(player, group, desk.page)
                        }
                    },
                ),
                onFailure = { viewer, _ ->
                    if (storage.pending) feedback(viewer, "processing", "<#ff9f0f>Принимаем товары…")
                    else feedback(viewer, "transfer-rejected", "<#ff9f0f>Нет места или этот товар не входит в список заказов.")
                },
            ))
        sessions[player.uniqueId] = desk
        render(desk)
        refreshTop(desk)
        config.string("boards.$group.desk-hint", "").takeIf { it.isNotBlank() }?.let {
            player.sendMessage(TextUtils.mm(it))
        }
    }
    private fun views(player: Player, group: String) = ContractsManager.currentPlayerViews(
        player.uniqueId, group, policy = ContractRankPolicyResolver.resolve(player),
    )
    private fun turnPage(desk: Desk, step: Int) {
        if (desk.storage.pending) return
        desk.page += step
        desk.weeklyTop = null
        desk.topFailed = false
        render(desk)
        refreshTop(desk)
    }

    private fun refreshTop(desk: Desk) {
        val scope = tasks ?: return
        if (!desk.session.isOpen || desk.topLoading) return
        val orders = views(desk.player, desk.group)
        val geometry = ContractDeskLayout.calculate(orders.size, desk.page)
        val page = geometry.page
        val contractIds = geometry.visibleOrderRange.map { orders[it].contract.id }
        desk.topLoading = true
        ContractWeeklyLeaderboardGui.load(contractIds = contractIds).whenCompleteSync(scope) { loaded, failure ->
            if (sessions[desk.player.uniqueId] !== desk || !desk.session.isOpen) return@whenCompleteSync
            desk.topLoading = false
            if (page != desk.page) { refreshTop(desk); return@whenCompleteSync }
            val wasFailed = desk.topFailed
            desk.topFailed = failure != null
            desk.weeklyTop = if (failure == null) loaded else null
            if (failure != null && !wasFailed) ContractsRuntime.logWarning("Contract desk leaderboard failed for ${desk.player.uniqueId}", failure)
            render(desk)
        }
    }
    private fun render(desk: Desk) {
        if (!desk.session.isOpen) return
        val orders = views(desk.player, desk.group)
        // A live catalog generation closes these sessions on reload. Between
        // weekly rotations retain the open chest size and paginate its capacity.
        val geometry = ContractDeskLayout.calculate(orders.size, desk.page)
        val pages = geometry.pageCount
        desk.page = geometry.page
        val visible = geometry.visibleOrderRange.map(orders::get)
        val layout = ContractsMenus.current().catalog.require(desk.menu)
        val inventory = desk.session.inventory
        val empty = ContractsMenus.item("contract-desk-empty")
        val leftSlots = layout.region(ContractsMenuSchema.CONTRACT_DESK_ORDERS).map { it.index } +
            (layout.slot("previous").index..layout.slot("next").index)
        leftSlots.forEach { inventory.setItem(it, empty.clone()) }
        visible.zip(geometry.orderSlots).forEach { (view, slot) ->
            val material = PaperContractItems.material(view.contract.itemKey) ?: return@forEach
            val definition = view.pricingDefinition ?: return@forEach
            val market = ContractMarketPricing.unitPayoutMinor(definition, view.pricingSupply, view.pricingAt)
            val availability = ContractBookAvailability.resolve(view, view.maxSubmissionQuantity,
                ContractOriginGate.canSubmit(desk.player, desk.group))
            val ready = availability == ContractBookAvailability.READY
            val top = desk.weeklyTop?.takeIf {
                it.leaderboard.weekStartsAt == ContractRotation.weekStart(System.currentTimeMillis())
            }
            val leaders = top?.leaderboard?.byContract?.get(view.contract.id).orEmpty().take(3)
            val topLines = if (top == null) listOf(if (desk.topFailed)
                text("top-unavailable", "<#b8b8b8>Топ временно недоступен.")
                else text("top-loading", "<#b8b8b8>Загружаем поставщиков…"))
            else if (leaders.isEmpty()) listOf(text("top-empty", "<#b8b8b8>Пока нет подтверждённых сдач."))
            else leaders.mapIndexed { index, leader -> text("top-entry", "<#ffcd70><place>. <#e6fff3><player> <#b8b8b8>— <#ffcd70><quantity> шт.",
                "place" to Component.text(index + 1), "player" to top.name(leader), "quantity" to Component.text(leader.quantity)) }
            val topWarning = if (top != null && view.contract.id in top.leaderboard.incompleteContracts)
                listOf(text("top-incomplete", "<#ff9f0f>Часть сдач ещё проверяется.")) else emptyList()
            inventory.setItem(slot, ContractsMenus.item("contract-desk-order", PaperMenuItemRenderContext(values = mapOf(
                "name" to Component.text(view.contract.displayName),
                "accepted" to when (view.contract.itemKey) {
                    PaperContractItems.ANY_RAW_FISH -> text("fish", "<#e6fff3>Треска, лосось, тропическая рыба, иглобрюх.")
                    PaperContractItems.CUSTOM_HARVEST ->
                        text("custom-harvest", "<#e6fff3>Плоды с грядок любого качества. Семена не подходят.")
                    PaperContractItems.CUSTOM_CATCH ->
                        text("custom-catch", "<#e6fff3>Особый улов любого размера, от сардины до тунца.")
                    else -> text("plain-item", "<#e6fff3>Принимается обычный предмет без переименования.")
                },
                "price" to Component.text(formatContractMoney(view.playerPayoutMinorPerUnit)),
                "base" to Component.text(formatContractMoney(definition.payoutMinorPerUnit)),
                "growth" to Component.text(contractPriceGrowth(definition.payoutMinorPerUnit, market)),
                "rank" to Component.text(contractPriceGrowth(10_000L, view.payoutBasisPoints.toLong())),
                "remaining" to Component.text(view.playerRemainingQuantity),
                "accepted-total" to Component.text(view.contract.acceptedQuantity),
                "target" to Component.text(view.contract.targetQuantity),
                "personal-accepted" to Component.text(view.playerAcceptedQuantity),
                "state" to if (ready)
                    text("accepting", "<#2bba43>Положите товар в ячейки справа и нажмите «Продать».")
                    else text("order-unavailable", "<#ff9f0f>Сейчас недоступен: <reason>", "reason" to
                        TextUtils.mm(config.string("defaults.availability.${availability.messageKey}", availability.fallback))),
            ), repeats = mapOf("weekly-leaders" to (topLines + topWarning).map { mapOf("line" to it) })))
                .withType(if (ready) material else Material.BARRIER))
        }
        inventory.setItem(layout.slot("sell").index, sellButton(desk, orders, pages))
        inventory.setItem(layout.slot("previous").index, ContractsMenus.item(desk.menu, "previous"))
        inventory.setItem(layout.slot("next").index, ContractsMenus.item(desk.menu, "next"))
        desk.session.refresh()
    }

    private fun sellButton(desk: Desk, orders: List<ResourceContractPlayerView>, pages: Int): ItemStack {
        val snapshot = desk.storage.snapshot()
        if (!desk.storage.pending && desk.result?.remaining != snapshot) desk.result = null
        val result = desk.result
        val offered = snapshot.filterNotNull().groupBy(PaperContractItems::keyOf)
        val originAllowed = ContractOriginGate.canSubmit(desk.player, desk.group)
        val states = offered.mapValues { (key, stacks) ->
            val amount = stacks.sumOf { it.amount }
            val candidates = matchingOrders(key, orders)
            candidates.map { view ->
                val availability = ContractBookAvailability.resolve(view, amount, originAllowed)
                if (!desk.storage.pending && availability == ContractBookAvailability.READY &&
                    ContractsManager.quote(desk.player, view.contract.id, minOf(amount, view.maxSubmissionQuantity)) == null)
                    ContractBookAvailability.UNAVAILABLE else availability
            }.let { reasons ->
                if (ContractBookAvailability.READY in reasons) ContractBookAvailability.READY
                else reasons.firstOrNull() ?: ContractBookAvailability.CLOSED
            }
        }
        val groups = mutableListOf<List<Component>>()
        if (pages > 1) groups += listOf(text("button.page", "<#b8b8b8>Страница <current> / <pages>",
            "current" to Component.text(desk.page + 1), "pages" to Component.text(pages)))
        val name = when {
            desk.storage.pending -> text("processing", "<#ff9f0f>Принимаем товары…")
            result?.review == true -> text("button.review", "<#c42323>Сдача на проверке")
            result != null && result.quantity > 0 -> text(
                if (offered.isEmpty()) "button.sold" else "button.partial",
                if (offered.isEmpty()) "<#2bba43>Сдано <quantity> шт. +<price><white>💰</white>"
                else "<#ff9f0f>Сдано частично +<price><white>💰</white>",
                "quantity" to Component.text(result.quantity), "price" to Component.text(formatContractMoney(result.payout)),
            )
            result?.rejection != null -> text("button.rejected", "<#ff9f0f>Не удалось сдать")
            offered.isEmpty() -> text("button.empty", "<#2bba43>Положите товары справа")
            states.values.all { it == ContractBookAvailability.PLAYER_CAP } -> text("button.cap", "<#ff9f0f>Лимит исчерпан")
            states.values.none { it == ContractBookAvailability.READY } -> text("button.blocked", "<#ff9f0f>Товары не принимаются")
            states.values.any { it != ContractBookAvailability.READY } -> text("button.mixed", "<#2bba43>Продать доступные товары")
            else -> text("button.sell", "<#2bba43>Продать")
        }
        if (desk.storage.pending) {
            groups += listOf(text("processing", "<#ff9f0f>Принимаем товары…"))
        } else {
            if (result != null && result.quantity > 0) {
                groups += listOf(text("success", "<#2bba43>Принято <quantity> шт. +<price><white>💰</white>",
                    "quantity" to Component.text(result.quantity), "price" to Component.text(formatContractMoney(result.payout))))
                groups += result.items.map { (name, amount) ->
                    itemLine("accepted", "<#8c8c8c>• <#b8b8b8>Сдано: <#e6fff3><item> <#92bed8>× <quantity>", name, amount)
                }
            }
            if (result?.review == true) groups += listOf(text("review", "<#c42323>Сдача остановлена для проверки. Не повторяйте её до разбора администратором."))
            result?.rejection?.let { groups += listOf(it) }
            offered.forEach { (key, stacks) ->
                val label = itemLabel(key, stacks.first(), orders)
                val amount = stacks.sumOf { it.amount }
                val item = if (result == null) itemLine("offered", "<#8c8c8c>• <#b8b8b8>К сдаче: <#e6fff3><item> <#92bed8>× <quantity>", label, amount)
                    else itemLine("remaining", "<#8c8c8c>• <#b8b8b8>Осталось: <#e6fff3><item> <#92bed8>× <quantity>", label, amount)
                val state = states.getValue(key)
                val reason = if (state == ContractBookAvailability.UNAVAILABLE)
                    text("button.unavailable", "<#ff9f0f>Приём сейчас недоступен. Попробуйте позже.")
                else TextUtils.mm(config.string("defaults.availability.${state.messageKey}", state.fallback))
                groups += listOf(item, text("button.state", "  <state>", "state" to reason))
            }
            if (result == null && offered.isEmpty()) groups += listOf(if (orders.isEmpty())
                text("empty", "<#ff9f0f>Сейчас открытых заказов нет.")
                else text("instruction", "<#e6fff3>Слева — заказы. Справа — товары для сдачи."))
            if (result?.review != true && ContractBookAvailability.READY in states.values)
                groups += listOf(text("button.action", "<#8c8c8c>[<#2bba43>▶<#8c8c8c>] <#2bba43>ЛКМ <#b8b8b8>— сдать доступные товары"))
        }
        return ContractsMenus.item(desk.menu, "sell", PaperMenuItemRenderContext(
            values = mapOf("name" to name, "status" to name,
                "page" to if (pages > 1) Component.text("Страница ${desk.page + 1} / $pages") else Component.empty()),
            repeats = mapOf("details" to groups.filter { it.isNotEmpty() }
                .flatMap { listOf(Component.empty()) + it }.map { mapOf("line" to it) }),
        ))
    }

    private fun itemLabel(key: String?, stack: ItemStack, orders: List<ResourceContractPlayerView>): Component =
        if (key == PaperContractItems.CUSTOM_HARVEST || key == PaperContractItems.CUSTOM_CATCH)
            orders.firstOrNull { it.contract.itemKey == key }?.let { Component.text(it.contract.displayName) }
                ?: stack.effectiveName()
        else if (key == null) text("unknown-item", "<#e6fff3>Другие предметы")
        else Component.translatable(stack.type.translationKey())

    private fun itemLine(key: String, fallback: String, item: Component, amount: Int) = text("button.$key", fallback,
        "item" to item, "quantity" to Component.text(amount))

    private fun nextQuote(offered: String?, amount: Int, orders: List<ResourceContractPlayerView>,
        quote: (String, Int) -> ContractSubmissionQuote?): ContractSubmissionQuote? =
        matchingOrders(offered, orders).mapNotNull { view ->
            // A shared network budget may fund a smaller batch than the order's
            // own budget. Never sweep unoffered items to fill that batch.
            quote(view.contract.id, minOf(amount, view.maxSubmissionQuantity))
                ?.let { view to it }
        }.sortedWith { a, b ->
            val price = (b.second.payoutMinor * a.second.quantity).compareTo(a.second.payoutMinor * b.second.quantity)
            if (price != 0) price else (a.first.contract.itemKey == PaperContractItems.ANY_RAW_FISH)
                .compareTo(b.first.contract.itemKey == PaperContractItems.ANY_RAW_FISH)
        }.firstOrNull()?.second

    private fun sell(desk: Desk) {
        if (desk.storage.pending || !desk.session.isOpen || desk.result?.review == true) return
        if (desk.storage.snapshot().all { it == null }) { render(desk); return }
        if (!ContractOriginGate.canSubmit(desk.player, desk.group)) {
            feedback(desk.player, "unavailable", "<#ff9f0f>Снова обратитесь к NPC, чтобы сдать товары.")
            return
        }
        if (desk.player.itemOnCursor.let { !it.type.isAir && it.amount > 0 }) {
            feedback(desk.player, "cursor-not-empty", "<#ff9f0f>Сначала положите предмет с курсора в инвентарь.")
            return
        }
        desk.storage.pending = true
        desk.result = null
        processing += desk.player.uniqueId
        render(desk)
        val acceptedItems = linkedMapOf<Component, Int>()
        fun finish(accepted: Long, payout: Long, review: Boolean = false, rejection: Component? = null) {
            desk.storage.pending = false
            processing -= desk.player.uniqueId
            desk.result = SaleResult(accepted, payout, acceptedItems.toMap(), desk.storage.snapshot(), review, rejection)
            if (desk.storage.currentSession()) {
                if (accepted > 0) desk.player.sendMessage(text("success", "<#2bba43>Принято <quantity> шт. +<price><white>💰</white>",
                    "quantity" to Component.text(accepted), "price" to Component.text(formatContractMoney(payout))))
                if (review) feedback(desk.player, "review", "<#c42323>Сдача остановлена для проверки. Не повторяйте её до разбора администратором.")
                else if (rejection != null) desk.player.sendActionBar(rejection)
                else if (desk.storage.snapshot().any { it != null }) feedback(desk.player, "not-accepted", "<#ff9f0f>Остаток не принят: проверьте лимиты заказов.")
                if (desk.session.isOpen) render(desk) else returnItems(desk)
                if (desk.session.isOpen) refreshTop(desk)
            }
        }
        fun submitNext(accepted: Long, payout: Long) {
            if (!desk.storage.currentSession()) return finish(accepted, payout)
            val orders = views(desk.player, desk.group)
            val offeredItems = desk.storage.snapshot().filterNotNull().groupBy(PaperContractItems::keyOf)
            val quote = offeredItems.entries.firstNotNullOfOrNull { (key, stacks) ->
                nextQuote(key, stacks.sumOf { it.amount }, orders)
                    { id, quantity -> ContractsManager.quote(desk.player, id, quantity) }
            }
            if (quote == null) { finish(accepted, payout); return }
            val view = orders.first { it.contract.id == quote.contractId }
            val prepared = try {
                desk.storage.prepare(view.contract.itemKey, quote.quantity)
            } catch (failure: Exception) {
                ContractsRuntime.logWarning("Could not save contract desk before submission for ${desk.player.uniqueId}", failure)
                finish(accepted, payout, rejection = text("save-failed", "<#ff9f0f>Не удалось сохранить инвентарь. Попробуйте ещё раз."))
                return
            }
            if (prepared == null) { finish(accepted, payout); return }
            ContractsManager.submit(desk.player, quote, offeredInventory = prepared).whenCompleteSync(requireNotNull(tasks)) { outcome, failure ->
                if (failure != null || outcome == null || outcome is ContractSubmissionOutcome.ManualReview || outcome is ContractSubmissionOutcome.Unavailable) {
                    if (desk.storage.currentSession() && outcome != null) {
                        desk.player.sendMessage(ContractPlayerMessages.render(outcome, config, desk.group))
                    }
                    finish(accepted, payout, review = true)
                } else if (outcome is ContractSubmissionOutcome.Committed) {
                    val remaining = desk.storage.snapshot().filterNotNull().groupBy(PaperContractItems::keyOf)
                    offeredItems.forEach { (key, stacks) ->
                        val removed = stacks.sumOf { it.amount } - remaining[key].orEmpty().sumOf { it.amount }
                        if (removed > 0) {
                            val label = itemLabel(key, stacks.first(), orders)
                            acceptedItems[label] = acceptedItems.getOrDefault(label, 0) + removed
                        }
                    }
                    if (desk.storage.currentSession()) desk.session.refresh()
                    submitNext(accepted + outcome.receipt.quantity, payout + outcome.receipt.payoutMinor)
                } else finish(accepted, payout, rejection = ContractPlayerMessages.render(outcome, config, desk.group))
            }
        }
        submitNext(0L, 0L)
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    fun afterTransfer(event: InventoryClickEvent) {
        val desk = sessions[event.whoClicked.uniqueId] ?: return
        if (event.view.topInventory !== desk.session.inventory) return
        desk.storage.persistTransfer()
        refreshAfterTransfer(desk)
    }
    private fun refreshAfterTransfer(desk: Desk) {
        tasks?.runLater(1L) {
            if (sessions[desk.player.uniqueId] === desk && desk.session.isOpen) render(desk)
        }
    }
    @EventHandler(priority = EventPriority.MONITOR)
    fun close(event: InventoryCloseEvent) {
        val desk = sessions[event.player.uniqueId] ?: return
        if (event.inventory !== desk.session.inventory) return
        sessions.remove(event.player.uniqueId, desk)
        returnItems(desk)
    }
    private fun returnItems(desk: Desk) {
        desk.storage.returnItems()
        if (!desk.storage.pending && desk.storage.snapshot().any { it != null }) desk.player.sendMessage(text("return-full",
            "<#ff9f0f>Инвентарь полон. Остаток сохранён у этого NPC — заберите его при следующем открытии."))
    }
    private fun feedback(player: Player, key: String, fallback: String) = player.sendActionBar(text(key, fallback))
    private fun text(key: String, fallback: String, vararg values: Pair<String, Component>): Component =
        TextUtils.mm(config.string("desk.$key", fallback), TagResolver.resolver(values.map { (name, value) -> Placeholder.component(name, value) }))
}

internal fun contractPriceGrowth(base: Long, current: Long): String {
    return ru.arc.contracts.api.ArcContractPresentation.priceGrowth(base, current)
}
