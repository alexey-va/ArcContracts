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
import org.bukkit.event.inventory.ClickType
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

/** Common NPC desk: native cloud-chest input, player-initiated close, durable contract escrow. */
object NpcContractDepositGui : Listener {
    private val sessions = mutableMapOf<UUID, Desk>()
    private val processing = mutableSetOf<UUID>()
    private var tasks: LifecycleTaskScope? = null
    private lateinit var config: ru.arc.config.Config
    private class Desk(val player: Player, val group: String, val storage: ContractDeskStorage, val rows: Int) {
        lateinit var session: PaperCloudStorageSession
        val menu = ContractsMenuSchema.CONTRACT_DESKS.getValue(rows)
        var page = 0
        var brought = emptySet<String>()
        var result: SaleResult? = null
        // The cloud session keeps this map and diffs it against the native slots on refresh.
        val decorations = mutableMapOf<Int, ItemStack>()
        var previewQueued = false
        var returnRequested = false
        var preview: List<ItemStack?> = emptyList()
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
        tasks?.runTimer(100, 100) { sessions.values.toList().forEach(::render) }
    }
    fun shutdown() {
        ContractWeeklyLeaderboardGui.shutdown()
        sessions.values.toList().forEach { it.returnRequested = true; it.session.close() }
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
        val geometry = ContractDeskLayout.calculate(orders.size, requestedPage)
        val storage = ContractDeskStorage(player, group, { offered -> matchingOrders(offered, views(player, group)).isNotEmpty() })
        storage.recover()
        val desk = Desk(player, group, storage, geometry.rows).apply {
            page = geometry.page
            // Rank once per visit, before opening. Shift-clicks must never move a card under the pointer.
            if (geometry.pageCount > 1) brought = broughtOrders(player.inventory.storageContents.toList(), orders)
        }
        prepareOrders(desk, orders, geometry)
        val content = PaperCloudStorageContent(
            decorations = desk.decorations,
            title = TextUtils.mm(config.string("boards.$group.desk-title", "<#20252b>Заказы · Сдача при закрытии")),
            background = ContractsMenus.background(desk.menu),
            buttons = mapOf(
                MenuElementId.of("sell") to PaperCloudStorageButton(sellButton(desk, orders, geometry.pageCount)) { sell(desk) },
                MenuElementId.of("previous") to PaperCloudStorageButton(ContractsMenus.item(desk.menu, "previous")) { turnPage(desk, -1) },
                MenuElementId.of("next") to PaperCloudStorageButton(ContractsMenus.item(desk.menu, "next")) { turnPage(desk, 1) },
                MenuElementId.of("fill") to PaperCloudStorageButton(ContractsMenus.item(desk.menu, "fill")) { fill(desk) },
                MenuElementId.of("take-back") to PaperCloudStorageButton(ContractsMenus.item(desk.menu, "take-back")) { takeBack(desk) },
                MenuElementId.of("weekly-top") to PaperCloudStorageButton(ContractsMenus.item(desk.menu, "weekly-top",
                    PaperMenuItemRenderContext(values = mapOf("click" to contractLeftClick)))) {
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
        )
        ContractsMenus.closeDialog(player)
        desk.session = ContractsMenus.openStorage(player, desk.menu, ContractsMenuSchema.CONTRACT_DESK_CONTENT, storage, content)
        if (!desk.session.isOpen) return
        sessions[player.uniqueId] = desk
        if (storage.recoveryOnly) feedback(player, "keep", "<#ffb277>Заберите остаток. Сдача отключена.")
        config.string("boards.$group.desk-hint", "").takeIf { it.isNotBlank() }?.let {
            player.sendMessage(TextUtils.mm(it))
        }
    }
    private fun views(player: Player, group: String) = ContractsManager.currentPlayerViews(
        player.uniqueId, group, policy = ContractRankPolicyResolver.resolve(player),
    )
    private fun fill(desk: Desk) {
        if (desk.storage.pending || desk.returnRequested || desk.result?.review == true || !desk.session.isOpen) return
        if (desk.storage.recoveryOnly) return feedback(desk.player, "keep", "<#ffb277>Заберите остаток. Сдача отключена.")
        if (!desk.player.itemOnCursor.type.isAir) return feedback(desk.player, "cursor-not-empty",
            "<#ff9f0f>Сначала положите предмет с курсора в инвентарь.")
        val buyers = ContractOriginGate.routes().values
        val active = ContractsManager.currentPlayerViews(
            desk.player.uniqueId, policy = ContractRankPolicyResolver.resolve(desk.player),
        ).filter { it.contract.group in buyers }
        if (desk.storage.fill(active) > 0) return render(desk)
        val orders = active.filter { it.contract.group == desk.group }
        val manual = desk.player.inventory.storageContents.any { stack ->
            stack != null && PaperContractItems.manualOnly(stack) && matchingOrders(stack, orders).isNotEmpty()
        }
        if (manual) feedback(desk.player, "manual", "<#ffb277>Ценные товары положите справа вручную.")
        else feedback(desk.player, "none-to-add", "<#ffb277>Больше нечего положить.")
    }

    private fun takeBack(desk: Desk) {
        if (desk.storage.pending || !desk.session.isOpen) return
        returnItems(desk)
        if (!desk.storage.recoveryOnly) feedback(desk.player, "returned", "<#85dfc4>Товары возвращены.")
        desk.returnRequested = false
        render(desk)
    }

    private fun turnPage(desk: Desk, step: Int) {
        if (desk.storage.pending) return
        desk.page += step
        render(desk)
    }

    private fun render(desk: Desk) {
        if (!desk.session.isOpen) return
        val orders = views(desk.player, desk.group)
        val geometry = ContractDeskLayout.calculate(orders.size, desk.page)
        desk.page = geometry.page
        prepareOrders(desk, orders, geometry)
        updateSellButton(desk, orders, geometry.pageCount)
        desk.session.refresh()
    }

    private fun updateSellButton(desk: Desk, orders: List<ResourceContractPlayerView>, pages: Int) {
        val slot = ContractsMenus.current().catalog.require(desk.menu).slot("sell").index
        val item = sellButton(desk, orders, pages)
        val inventory = desk.session.inventory
        if (inventory.getItem(slot) != item) inventory.setItem(slot, item)
    }

    private fun prepareOrders(
        desk: Desk,
        orders: List<ResourceContractPlayerView>,
        geometry: ContractDeskLayout.Geometry,
    ) {
        val empty = ContractsMenus.item("contract-desk-empty")
        val originAllowed = ContractOriginGate.canSubmit(desk.player, desk.group)
        val current = ContractWeeklyLeaderboardGui.current()
        val top = current.loaded
        val ranked = if (desk.brought.isEmpty()) orders else orders.sortedByDescending { it.contract.id in desk.brought }
        val cards = mutableMapOf<Int, ItemStack>()
        repeat(ContractDeskLayout.ORDERS_PER_PAGE) { offset ->
            val slot = ContractDeskLayout.DEPOSIT_CAPACITY + offset
            cards[slot] = empty
            if (offset >= geometry.orderSlots.size) return@repeat
            val view = ranked[geometry.visibleOrderRange.first + offset]
            val material = PaperContractItems.material(view.contract.itemKey) ?: return@repeat
            val definition = view.pricingDefinition ?: return@repeat
            val market = ContractMarketPricing.unitPayoutMinor(definition, view.pricingSupply, view.pricingAt)
            val availability = ContractBookAvailability.resolve(view, view.maxSubmissionQuantity, originAllowed)
            val ready = availability == ContractBookAvailability.READY
            val leaders = top?.leaderboard?.byContract?.get(view.contract.id).orEmpty().take(3)
            val topLines = if (top == null) listOf(if (current.failed)
                text("top-unavailable", "<#b8b8b8>Топ временно недоступен.")
                else text("top-loading", "<#b8b8b8>Загружаем поставщиков…"))
            else if (leaders.isEmpty()) listOf(text("top-empty", "<#b8b8b8>Пока нет подтверждённых сдач."))
            else leaders.mapIndexed { index, leader -> text("top-entry", "<#ffcd70><place>. <#e6fff3><player> <#b8b8b8>— <#ffcd70><quantity> шт.",
                "place" to Component.text(index + 1), "player" to top.player(leader), "quantity" to Component.text(leader.quantity)) }
            val topWarning = buildList {
                if (top != null && view.contract.id in top.leaderboard.incompleteContracts)
                    add(text("top-incomplete", "<#ff9f0f>Часть сдач ещё проверяется."))
                if (top != null && current.failed) add(text("top-stale", "<#ffb277>Не удалось обновить топ."))
            }
            cards[slot] = ContractsMenus.item("contract-desk-order", PaperMenuItemRenderContext(values = mapOf(
                "name" to Component.text(view.contract.displayName),
                "accepted" to when (view.contract.itemKey) {
                    PaperContractItems.ANY_RAW_FISH -> text("fish", "<#e6fff3>Треска, лосось, тропическая рыба, иглобрюх.")
                    PaperContractItems.CUSTOM_HARVEST ->
                        text("custom-harvest", "<#e6fff3>Плоды с грядок любого качества. Семена не подходят.")
                    PaperContractItems.CUSTOM_CATCH ->
                        text("custom-catch", "<#e6fff3>Особый улов любого размера, от сардины до тунца.")
                    ContractKitchen.PREPARED -> text("prepared", "<#e6fff3>Блюда, выпечка и сладости из рецептов сервера.")
                    ContractKitchen.PRODUCE -> text("produce", "<#e6fff3>Фрукты, овощи и ингредиенты из рецептов сервера.")
                    ContractItemFamilies.LOGS -> text("logs", "<#e6fff3>Любая порода, включая обтёсанные брёвна и стебли.")
                    ContractItemFamilies.PLANKS -> text("planks", "<#e6fff3>Подходят любые доски, включая бамбуковые.")
                    ContractItemFamilies.WOOL -> text("wool", "<#e6fff3>Подходит шерсть любого цвета.")
                    "minecraft:milk_bucket", "minecraft:honey_bottle", "minecraft:beetroot_soup",
                    "minecraft:mushroom_stew", "minecraft:rabbit_stew", "minecraft:suspicious_stew" ->
                        text("container", "<#e6fff3>Сдаётся вместе с тарой.")
                    else -> if (PaperContractItems.manualOnly(view.contract.itemKey))
                        text("manual", "<#ffb277>Ценные товары положите справа вручную.")
                    else text("plain-item", "<#e6fff3>Принимается обычный предмет без переименования.")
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
                    text("accepting", "<#2bba43>Положите товар справа и закройте окно.")
                    else text("order-unavailable", "<#ff9f0f>Сейчас недоступен: <reason>", "reason" to
                        TextUtils.mm(config.string("defaults.availability.${availability.messageKey}", availability.fallback))),
            ), repeats = mapOf("weekly-leaders" to (topLines + topWarning).map { mapOf("line" to it) })))
                .withType(if (ready) material else Material.BARRIER)
        }
        desk.decorations.putAll(cards)
    }

    private fun sellButton(desk: Desk, orders: List<ResourceContractPlayerView>, pages: Int): ItemStack {
        val snapshot = desk.storage.snapshot()
        if (!desk.storage.pending && desk.result?.review != true && desk.result?.remaining != snapshot) desk.result = null
        val result = desk.result
        val offered = snapshot.filterNotNull().groupBy(PaperContractItems::keyOf)
        val originAllowed = ContractOriginGate.canSubmit(desk.player, desk.group)
        val quantities = offered.mapValues { (_, stacks) -> stacks.sumOf { it.amount } }
        val checked = mutableMapOf<String, ContractBookAvailability>()
        val quoted = mutableSetOf<String>()
        val states = offered.mapValues { (key, _) ->
            matchingOrders(key, orders).map { view ->
                checked.getOrPut(view.contract.id) {
                    val amount = ContractItemFamilies.members(view.contract.itemKey)
                        ?.sumOf { quantities[it] ?: 0 } ?: quantities.getValue(key)
                    val availability = ContractBookAvailability.resolve(view, amount, originAllowed)
                    if (!desk.storage.pending && availability == ContractBookAvailability.READY &&
                        ContractsManager.quote(desk.player, view.contract.id, minOf(amount, view.maxSubmissionQuantity)) == null)
                        ContractBookAvailability.UNAVAILABLE else availability.also {
                            if (it == ContractBookAvailability.READY) quoted.add(view.contract.id)
                        }
                }
            }.let { reasons ->
                if (ContractBookAvailability.READY in reasons) ContractBookAvailability.READY
                else reasons.firstOrNull() ?: ContractBookAvailability.CLOSED
            }
        }
        val planned = if (result != null || desk.storage.pending || desk.storage.recoveryOnly || quoted.isEmpty()) emptyList()
            else ContractOfferPlanner.plan(snapshot, orders.filter { it.contract.id in quoted })
        val quantity = planned.sumOf { it.quantity }
        val excess = snapshot.sumOf { it?.amount ?: 0 } - quantity
        val groups = mutableListOf<List<Component>>()
        if (pages > 1) groups += listOf(text("button.page", "<#b8b8b8>Страница <current> / <pages>",
            "current" to Component.text(desk.page + 1), "pages" to Component.text(pages)))
        val name = when {
            desk.storage.pending -> text("processing", "<#ff9f0f>Принимаем товары…")
            desk.storage.recoveryOnly -> text("keep", "<#ffb277>Заберите остаток. Сдача отключена.")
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
            quantity == 0 -> text("button.blocked", "<#ff9f0f>Товары не принимаются")
            else -> text("button.estimate", "<#f4d87a>К сдаче <quantity> шт. · ≈<price><white>💰</white>",
                "quantity" to Component.text(quantity), "price" to Component.text(formatContractMoney(planned.sumOf { it.payoutMinor })))
        }
        if (desk.preview != snapshot) {
            desk.preview = snapshot
            if (offered.isNotEmpty() && result == null && !desk.storage.pending && !desk.storage.recoveryOnly) {
                desk.player.sendActionBar(name)
            }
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
                else text("instruction", "<#e6fff3>Положите товары справа. Закройте окно для сдачи."))
            if (quantity > 0) groups += buildList<Component> {
                if (excess > 0) add(text("button.excess", "<#ffb277>Вернём <quantity> шт.", "quantity" to Component.text(excess)))
                add(text("button.auto", "<#85dfc4>Закройте окно, чтобы сдать товары."))
                val action = config.string("boards.${desk.group}.desk-action",
                    config.string("desk.button.action", "<#92bed8><click> <#e8dfd2>Сдать сейчас"))
                add(TextUtils.mm(action, Placeholder.component("click", contractLeftClick)))
            }
        }
        return ContractsMenus.item(desk.menu, "sell", PaperMenuItemRenderContext(
            values = mapOf("name" to name, "status" to name,
                "page" to if (pages > 1) Component.text("Страница ${desk.page + 1} / $pages") else Component.empty()),
            repeats = mapOf("details" to groups.filter { it.isNotEmpty() }
                .flatMap { listOf(Component.empty()) + it }.map { mapOf("line" to it) }),
        ))
    }

    private fun itemLabel(key: String?, stack: ItemStack, orders: List<ResourceContractPlayerView>): Component =
        when (key) {
            PaperContractItems.CUSTOM_HARVEST, PaperContractItems.CUSTOM_CATCH,
            ContractKitchen.PREPARED, ContractKitchen.PRODUCE ->
                orders.firstOrNull { it.contract.itemKey == key }?.let { Component.text(it.contract.displayName) }
                    ?: stack.effectiveName()
            null -> text("unknown-item", "<#e6fff3>Другие предметы")
            else -> Component.translatable(stack.type.translationKey())
        }

    private fun itemLine(key: String, fallback: String, item: Component, amount: Int) = text("button.$key", fallback,
        "item" to item, "quantity" to Component.text(amount))

    private fun sell(desk: Desk, closing: Boolean = false) {
        if (desk.storage.pending || (!closing && !desk.session.isOpen) || desk.result?.review == true ||
            desk.storage.recoveryOnly || desk.returnRequested || !desk.storage.currentSession()) return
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
            }
        }
        fun submitNext(accepted: Long, payout: Long) {
            if (!desk.storage.currentSession()) return finish(accepted, payout)
            val orders = views(desk.player, desk.group)
            val offeredItems = desk.storage.snapshot().filterNotNull().groupBy(PaperContractItems::keyOf)
            val stock = offeredItems.entries.mapNotNull { (key, stacks) ->
                key?.let { it to stacks.sumOf { stack -> stack.amount } }
            }.toMap()
            // Never submit an estimate. Ask the same coordinator again for every batch.
            val quotes = mutableMapOf<String, ContractSubmissionQuote>()
            val next = ContractOfferPlanner.choose(stock, orders) { view, amount ->
                val batch = ContractOfferPlanner.nextBatch(view, amount)
                if (!batch.canSubmit) return@choose null
                ContractsManager.quote(desk.player, view.contract.id, batch.selected)?.let { quote ->
                    quotes[view.contract.id] = quote
                    ContractPlannedOffer(view, quote.quantity, quote.payoutMinor)
                }
            }
            if (next == null) { finish(accepted, payout); return }
            val view = next.view
            val quote = quotes.getValue(view.contract.id)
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
                    if (desk.storage.currentSession() && desk.session.isOpen) desk.session.refresh()
                    submitNext(accepted + outcome.receipt.quantity, payout + outcome.receipt.payoutMinor)
                } else finish(accepted, payout, rejection = ContractPlayerMessages.render(outcome, config, desk.group))
            }
        }
        submitNext(0L, 0L)
    }
    // Handle tray moves synchronously, just like Shift. Core defers navigation actions by a tick,
    // so using a navigation callback here could silently drop a click immediately followed by Escape.
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun transferButton(event: InventoryClickEvent) {
        val desk = sessions[event.whoClicked.uniqueId] ?: return
        if (!desk.session.isOpen || event.view.topInventory !== desk.session.inventory ||
            event.rawSlot !in 0 until desk.session.inventory.size ||
            event.click != ClickType.LEFT && event.click != ClickType.RIGHT) return
        val layout = ContractsMenus.current().catalog.require(desk.menu)
        when (event.rawSlot) {
            layout.slot("fill").index -> {
                event.isCancelled = true
                fill(desk)
            }
            layout.slot("take-back").index -> {
                event.isCancelled = true
                if (!desk.storage.pending) {
                    desk.returnRequested = true
                    takeBack(desk)
                }
            }
            layout.slot("weekly-top").index -> {
                if (desk.storage.pending) event.isCancelled = true else desk.returnRequested = true
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    fun afterTransfer(event: InventoryClickEvent) {
        val desk = sessions[event.whoClicked.uniqueId] ?: return
        if (event.view.topInventory !== desk.session.inventory) return
        if (!desk.storage.persistTransfer() || desk.previewQueued) return
        desk.previewQueued = true
        tasks?.runLater(1L) {
            desk.previewQueued = false
            if (sessions[desk.player.uniqueId] !== desk || !desk.session.isOpen) return@runLater
            val orders = views(desk.player, desk.group)
            updateSellButton(desk, orders, ContractDeskLayout.calculate(orders.size, desk.page).pageCount)
        }
    }
    @EventHandler(priority = EventPriority.MONITOR)
    fun close(event: InventoryCloseEvent) {
        val desk = sessions[event.player.uniqueId] ?: return
        if (event.inventory !== desk.session.inventory) return
        val id = event.player.uniqueId
        sessions.remove(id, desk)
        if (desk.storage.pending) return // The single in-flight submission owns cleanup.
        val scope = tasks
        val staged = desk.storage.snapshot()
        if (scope == null || event.reason != InventoryCloseEvent.Reason.PLAYER || desk.returnRequested ||
            desk.storage.recoveryOnly || desk.result?.review == true || desk.result?.remaining == staged ||
            staged.none { it != null }) {
            returnItems(desk)
            return
        }
        // Wait for vanilla to return the cursor. Block reopening while this exact tray is being settled.
        processing += id
        scope.runLater(1) {
            processing -= id
            if (!desk.storage.currentSession()) return@runLater
            if (desk.storage.snapshot() == staged) {
                desk.result = null
                sell(desk, closing = true)
            }
            if (!desk.storage.pending && desk.result == null) returnItems(desk)
        }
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

internal fun broughtOrders(stacks: List<ItemStack?>, orders: List<ResourceContractPlayerView>): Set<String> {
    val keys = stacks.mapNotNullTo(mutableSetOf()) { it?.let(PaperContractItems::keyOf) }
    return orders.mapNotNullTo(mutableSetOf()) { order ->
        order.contract.id.takeIf { keys.any { key -> PaperContractItems.matchesKey(order.contract.itemKey, key) } }
    }
}

internal fun contractPriceGrowth(base: Long, current: Long): String {
    return ru.arc.contracts.api.ArcContractPresentation.priceGrowth(base, current)
}
