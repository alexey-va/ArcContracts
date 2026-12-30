package ru.arc.contracts

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import ru.arc.config.Config
import ru.arc.config.ConfigManager
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogBody
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogInputId
import ru.arc.paper.menu.PaperDialogNavigation
import ru.arc.paper.menu.PaperDialogNumberRangeInput
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.util.TextUtils
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

object NpcContractsGui {
    private val groupPattern = Regex("[a-z0-9][a-z0-9_-]{2,47}")
    private val asyncGenerations = mutableMapOf<UUID, UUID>()
    private val INSPECT_ONLY = setOf(ContractBookAvailability.COMPLETED, ContractBookAvailability.PLAYER_CAP, ContractBookAvailability.BUDGET_EXHAUSTED)

    private lateinit var contractGuiConfig: Config

    private var tracking: ContractTrackingRuntime? = null
    private var tasks: LifecycleTaskScope? = null

    fun start(configuration: Config = ConfigManager.of(ContractsRuntime.legacyDataPath, "guis/contracts.yml")) {
        shutdown()
        contractGuiConfig = configuration
        tasks = LifecycleTaskScope()
        NpcContractDepositGui.start(configuration)
        val redis = ContractsRuntime.redis ?: return
        tracking = ContractTrackingRuntime(
            ContractsRuntime.plugin, RedisContractTrackingStore(redis, ContractsRuntime.gson),
            currentViews = { playerId, now ->
                val player = ContractsRuntime.plugin.server.getPlayer(playerId)
                if (player == null) emptyList() else ContractsManager.currentPlayerViews(
                    playerId, now = now, policy = ContractRankPolicyResolver.resolve(player),
                )
            },
            presentation = ContractTrackingPresentation(
                showProgress = { player, status ->
                    val view = ContractsManager.currentViews().firstOrNull { it.id == status.state.contractId }
                    if (view != null) player.sendActionBar(trackingText("progress", view.displayName, status))
                },
                notifyCompleted = { player, status ->
                    val view = ContractsManager.currentViews().firstOrNull { it.id == status.state.contractId }
                    if (view != null) player.sendMessage(trackingText("completed", view.displayName, status))
                },
            ),
        ).also { it.start() }
    }

    fun shutdown() {
        NpcContractDepositGui.shutdown()
        tasks?.close()
        tasks = null
        tracking?.close()
        tracking = null
        asyncGenerations.clear()
    }

    private fun trackingText(key: String, name: String, status: ContractTrackingStatus): Component {
        val path = "tracking.$key"
        val fallback = if (key == "completed")
            "<green>Ресурсы собраны: {name} · {current}/{target}. <gray>Проверьте условия в книге заказов."
        else "<aqua>{name} <white>{current}/{target} <gray>для сдачи"
        return localizedContractsText(
            messagePath = path,
            configuredText = boardString("all", path, fallback),
            fallback = fallback,
            values = mapOf(
                "name" to Component.text(name),
                "current" to Component.text(status.currentQuantity),
                "target" to Component.text(status.targetQuantity),
            ),
        )
    }

    fun openSources(player: Player) {
        ContractsMenus.beginDialogFlow(player)
        showSources(player)
    }

    /** Browsing never grants permission to hand in items at an NPC desk. */
    fun openList(player: Player, group: String = "all") {
        if (!groupPattern.matches(group)) {
            player.sendActionBar(message("all", "messages.invalid-group", "<red>Эта книга заказов настроена неверно."))
            return
        }
        ContractsMenus.beginDialogFlow(player)
        showList(player, group, 0)
    }

    fun openHand(player: Player) {
        ContractsMenus.beginDialogFlow(player)
        showList(player, "all", 0, byHand = true)
    }

    fun openInventoryOffers(player: Player) {
        ContractsMenus.beginDialogFlow(player)
        showInventoryOffers(player)
    }

    fun openDetail(player: Player, group: String, contractId: String, requestedQuantity: Int? = null) {
        if (!groupPattern.matches(group) || !groupPattern.matches(contractId)) {
            player.sendActionBar(message("all", "messages.invalid-group", "<red>Эта книга заказов настроена неверно."))
            return
        }
        ContractsMenus.beginDialogFlow(player)
        showDetail(player, group, contractId, requestedQuantity)
    }

    private data class CatalogEntry(
        val view: ResourceContractPlayerView,
        val available: Int,
        val selection: ContractQuantitySelection,
        val availability: ContractBookAvailability,
    )

    private fun showSources(player: Player) {
        val layout = ContractBookLayout(player)
        val entries = catalogEntries(player, "all", System.currentTimeMillis())
        val counts = entries.groupingBy { it.view.contract.group }.eachCount()
        val buttons = SOURCES.map { group ->
            val count = if (group == "all") entries.size else counts[group] ?: 0
            val button = PaperDialogButton(
                action("source_$group"),
                light("${groupName(group)} ›", sourceColor(group)),
                tooltip(dialogText(
                    group,
                    "source.tooltip",
                    "<#e8dfd2>Открыть заказы этого источника · открыто: <orders>.",
                    "orders" to light(count.toString(), sourceColor(group)),
                )),
                width = HALF_BUTTON_WIDTH,
            ) { showList(player, group, 0) }
            layout.icon(button, ContractBookLayout.sourceIcon(group))
        }
        val title = dialogText("all", "source.title", "<#f4d87a><bold>Источники заказов")
        val screen = PaperDialogScreen(
            id = "contracts.sources",
            title = layout.heading(title),
            externalTitle = title,
            buttons = buttons + layout.icon(handButton(HALF_BUTTON_WIDTH), ContractBookLayout.SEARCH) +
                inventoryButton(layout, HALF_BUTTON_WIDTH),
            columns = 2,
        )
        showDialog(player, screen) { showSources(player) }
    }

    private fun handButton(width: Int) = PaperDialogButton(
        action("hand"), dialogText("all", "hand.button", "<#ffffff>По предмету в руке ›"),
        tooltip(dialogText("all", "hand.tooltip", "<#e8dfd2>Найти заказы по предмету в основной руке. Предмет останется у вас.")),
        width = width,
    ) { showList(it.player, "all", 0, byHand = true) }

    private fun inventoryButton(layout: ContractBookLayout, width: Int = ACTION_WIDTH) = layout.icon(PaperDialogButton(
        action("inventory"), dialogText("all", "inventory.button", "<#ffffff>Что я могу продать?"),
        tooltip(dialogText("all", "inventory.tooltip", "<#e8dfd2>Найти покупателей для вещей в инвентаре.")),
        width = width,
    ) { showInventoryOffers(it.player) }, ContractBookLayout.INVENTORY)

    private fun plannedOffers(player: Player, orders: List<ResourceContractPlayerView>, now: Long): List<ContractPlannedOffer> {
        val buyers = ContractOriginGate.routes().values
        return ContractOfferPlanner.plan(
            player.inventory.storageContents.toList(), orders.filter { it.contract.group in buyers }, now, catalogOrder = true,
        )
    }

    // Survival is a read-only replica. Only the leader needs to have a local payment provider.
    private fun inventoryOffers(player: Player): Map<String, List<ContractPlannedOffer>>? {
        if (!ContractsManager.isAvailable() || !ContractsManager.enabled() ||
            ContractsManager.isLeader() && !ContractsManager.submissionsEnabled()) return null
        val now = System.currentTimeMillis()
        val orders = ContractsManager.currentPlayerViews(player.uniqueId, now = now, policy = ContractRankPolicyResolver.resolve(player))
        return plannedOffers(player, orders, now).groupBy { it.view.contract.group }
    }

    private fun showInventoryOffers(player: Player, changed: Boolean = false) {
        val layout = ContractBookLayout(player)
        val buyers = inventoryOffers(player)
        val title = dialogText("all", "inventory.title", "<#f4d87a><bold>Что я могу продать?")
        val lines = mutableListOf<Component>()
        val buttons = mutableListOf<PaperDialogButton>()
        if (changed && buyers != null) lines += offersChanged()
        if (buyers.isNullOrEmpty()) {
            lines += if (buyers == null) dialogText("all", "inventory.failed",
                "<#ff6b61>Заказы недоступны. Попробуйте ещё раз.")
            else dialogText("all", "inventory.empty", "<#e8dfd2>В инвентаре нет товаров для открытых заказов.")
        } else {
            buyers.entries.forEachIndexed { index, (group, offers) ->
                val buyer = buyerName(group)
                val place = BuyerDesk.entries.firstOrNull { it.group == group }?.place ?: groupName(group)
                if (lines.isNotEmpty()) lines += Component.empty()
                lines += Component.empty().append(light(buyer, sourceColor(group)).decorate(TextDecoration.BOLD))
                    .append(light(" · $place · ")).append(price(offers.sumOf { it.payoutMinor }))
                lines += layout.itemLines(offers.map {
                    light(plainName(it.view), WHITE).append(light(" × ${it.quantity}", SUCCESS_COLOR))
                }, light(" · ", WARM_COLOR))
                routeButton(player, layout, group, index,
                    valid = { offers.sameOffers(inventoryOffers(player)?.get(group)) },
                    refresh = { showInventoryOffers(player, changed = true) },
                )?.let(buttons::add)
            }
            lines += Component.empty()
            lines += dialogText("all", "inventory.estimate", "<#e8dfd2>Суммы примерные. Продажа на спавне.")
        }
        // A route can also start on an order card before the player collects a full batch.
        val otherRoute = BuyerDesk.entries.firstOrNull {
            it.group !in buyers.orEmpty() && ContractBuyerRoutes.isActive(player, it.group)
        }
        if (otherRoute != null) {
            routeButton(player, layout, otherRoute.group, buyers.orEmpty().size,
                valid = { false }, refresh = { showInventoryOffers(player) },
            )?.let(buttons::add)
        }
        buttons += layout.icon(PaperDialogButton(
            action("book"), dialogText("all", "inventory.book", "<#f4d87a>Книга заказов ›"),
            tooltip(dialogText("all", "inventory.book-tooltip", "<#e8dfd2>Посмотреть все заказы, цены и лимиты.")),
            width = BUYER_ACTION_WIDTH,
        ) { showList(it.player, "all", 0) }, ContractBookLayout.BOOK)
        if (buyers.isNullOrEmpty()) buttons += refreshButton(layout, "all", BUYER_ACTION_WIDTH) { showInventoryOffers(it) }
        val screen = PaperDialogScreen(
            id = "contracts.inventory", title = layout.heading(title), externalTitle = title,
            body = listOf(layout.panel(*lines.toTypedArray())), buttons = buttons,
        )
        showDialog(player, screen) { showInventoryOffers(player) }
    }

    private fun offersChanged() = dialogText("all", "inventory.changed",
        "<#ffb277>Условия изменились. Проверьте заказы.")

    private enum class RouteAction(val key: String, val label: String, val tooltip: String, val icon: Int) {
        START("route", "<#92bed8>Показать путь", "<#e8dfd2>Показать дорогу до покупателя на спавне.", ContractBookLayout.ROUTE),
        SPAWN("spawn", "<#92bed8>На спавн", "<#e8dfd2>Перейти на спавн и найти покупателя.", ContractBookLayout.SPAWN),
        STOP("stop", "<#ffffff>Скрыть путь", "<#e8dfd2>Убрать подсказки маршрута.", ContractBookLayout.ROUTE),
    }

    private fun routeAction(player: Player, group: String): RouteAction? = when {
        group !in ContractOriginGate.routes().values || BuyerDesk.entries.none { it.group == group } -> null
        ContractOriginGate.isInOrigin(player) ->
            if (ContractBuyerRoutes.isActive(player, group)) RouteAction.STOP else RouteAction.START
        ContractsRuntime.serverName.equals("survival", ignoreCase = true) -> RouteAction.SPAWN
        else -> null
    }

    private fun routeButton(
        player: Player, layout: ContractBookLayout, group: String, index: Int? = null,
        valid: () -> Boolean, refresh: () -> Unit,
    ): PaperDialogButton? {
        val route = routeAction(player, group) ?: return null
        val label = dialogText(group, "inventory.${route.key}", route.label)
        val button = PaperDialogButton(
            action(if (index == null) "route" else "route_$index"),
            if (index == null) label else label.append(light(" · ${buyerName(group)}", WHITE)),
            tooltip(
                availabilityComponent(group, ContractBookAvailability.ORIGIN_REQUIRED),
                if (route != RouteAction.STOP) deskMenuHint(group, layout) else null,
                dialogText(group, "inventory.${route.key}-tooltip", route.tooltip),
            ),
            width = if (index == null) ACTION_WIDTH else BUYER_ACTION_WIDTH,
        ) {
            if (routeAction(player, group) != route || route != RouteAction.STOP && !valid()) {
                refresh()
            } else {
                ContractsMenus.closeDialog(player)
                if (route == RouteAction.STOP) ContractBuyerRoutes.stop(player)
                else ContractBuyerJourney.start(player, group)
            }
        }
        return layout.icon(button, route.icon)
    }

    private fun deskMenuHint(group: String, layout: ContractBookLayout): Component? {
        val fallback = when (group) {
            "food_orders" -> "<#e8dfd2><use> по Матео → <#ffb277>«Сдать продукты»<#e8dfd2>."
            "furniture_orders" -> "<#e8dfd2><use> по Макару → <#ffb277>«Сдать материалы»<#e8dfd2>."
            else -> return null
        }
        return dialogText(group, "detail.purpose", fallback, "use" to layout.rightClick())
    }

    // pricingAt changes on every read. Only compare the order identity and the terms the player saw.
    private fun List<ContractPlannedOffer>.sameOffers(current: List<ContractPlannedOffer>?): Boolean =
        current != null && size == current.size && indices.all { index ->
            val old = this[index]
            val fresh = current[index]
            old.view.contract.sameOrder(fresh.view.contract) && old.quantity == fresh.quantity && old.payoutMinor == fresh.payoutMinor
        }

    private fun refreshButton(layout: ContractBookLayout, group: String, width: Int = ACTION_WIDTH, refresh: (Player) -> Unit) =
        layout.icon(PaperDialogButton(
            action("refresh"), dialogText(group, "buttons.refresh", "<#f4d87a>Обновить заказы"),
            tooltip(dialogText(group, "catalog.refresh-tooltip", "<#e8dfd2>Проверить, появились ли новые заказы.")),
            width = width,
        ) { refresh(it.player) }, ContractBookLayout.REFRESH)

    private fun showList(player: Player, group: String, requestedPage: Int, byHand: Boolean = false) {
        if (group != "all" && ContractOriginGate.canSubmit(player, group)) {
            NpcContractDepositGui.open(player, group)
            return
        }
        val now = System.currentTimeMillis()
        val held = if (byHand) player.inventory.itemInMainHand else null
        val entries = catalogEntries(player, group, now, held)
        val pages = ((entries.size + PAGE_SIZE - 1) / PAGE_SIZE).coerceAtLeast(1)
        val page = requestedPage.coerceIn(0, pages - 1)
        val pageEntries = entries.drop(page * PAGE_SIZE).take(PAGE_SIZE)
        val layout = ContractBookLayout(player)
        val buttons = mutableListOf<PaperDialogButton>()
        if (!byHand && group == "all") buttons += inventoryButton(layout)
        pageEntries.forEachIndexed { index, entry ->
            buttons += PaperDialogButton(
                action("order_$index"),
                orderLabel(layout, entry),
                orderTooltip(entry),
                width = ContractBookLayout.WIDTH,
            ) {
                if (byHand && catalogEntries(player, group, System.currentTimeMillis(), player.inventory.itemInMainHand)
                        .none { current -> current.view.contract.sameOrder(entry.view.contract) }) {
                    showList(player, group, page, byHand = true)
                } else showDetail(player, group, entry.view.contract.id, null)
            }
        }
        if (pageEntries.isEmpty()) buttons += refreshButton(layout, group) { showList(it, group, page, byHand) }
        if (byHand) buttons += layout.icon(PaperDialogButton(
            action("all"), light("${groupName("all")} ›", TRADE_COLOR),
            tooltip(dialogText("all", "hand.all-tooltip", "<#e8dfd2>Открыть книгу без фильтра по предмету.")),
            width = ACTION_WIDTH,
        ) { showList(it.player, "all", 0) }, ContractBookLayout.BOOK)
        else if (group == "all") buttons += layout.icon(handButton(ACTION_WIDTH), ContractBookLayout.SEARCH)

        fun pageLabel(index: Int) = dialogText(
            group, "catalog.page", "<#e8dfd2>Страница <page> <#d7b486>из <pages>",
            "page" to light((index + 1).toString(), TRADE_COLOR).decorate(TextDecoration.BOLD),
            "pages" to light(pages.toString(), WHITE),
        )

        fun pageButton(target: Int): PaperDialogButton? {
            if (target !in 0 until pages) return null
            val previous = target < page
            val id = if (previous) "previous" else "next"
            val caption = light(dialogPlain("all", "pagination.$id",
                if (previous) "Предыдущая страница" else "Следующая страница"), PAGE_COLOR)
            val range = dialogText(
                group, "catalog.page-tooltip", "<#e8dfd2>Заказы <first>–<last> из <orders>",
                "first" to light((target * PAGE_SIZE + 1).toString(), WHITE),
                "last" to light(minOf((target + 1) * PAGE_SIZE, entries.size).toString(), WHITE),
                "orders" to light(entries.size.toString(), WHITE),
            )
            val button = PaperDialogButton(action(id), caption, tooltip(pageLabel(target), range), width = ACTION_WIDTH) {
                showList(it.player, group, target, byHand)
            }
            return if (previous) layout.icon(PaperDialogNavigation.previous(button, caption), ContractBookLayout.PREVIOUS)
                else layout.icon(PaperDialogNavigation.next(button, caption), ContractBookLayout.NEXT)
        }

        val summary = when {
            held != null -> layout.panel(handSummary(held, entries.size))
            entries.isEmpty() -> layout.panel(dialogText(group, "catalog.empty",
                "<#e8dfd2>Сейчас открытых заказов нет. Загляните позже."))
            else -> catalogSummary(layout, group, entries, plannedOffers(player, entries.map { it.view }, now).size)
        }
        val header = if (pages == 1) summary else PaperDialogBody(
            summary.text.append(Component.text("\n\n")).append(pageLabel(page)), BODY_WIDTH,
        )
        val title = if (byHand) dialogText(group, "hand.title", "<#f4d87a><bold>Заказы по предмету")
            else dialogText(group, "catalog.title", "<#f4d87a><bold>Книга заказов")
        val screen = PaperDialogScreen(
            id = if (byHand) "contracts.hand" else "contracts.catalog",
            title = layout.heading(title),
            externalTitle = title,
            body = listOf(header),
            buttons = buttons,
            columns = 1,
        )
        val paged = PaperDialogNavigation.bottom(screen, pageButton(page - 1), pageButton(page + 1))
        showDialog(player, paged) { showList(player, group, page, byHand) }
    }

    private fun catalogSummary(layout: ContractBookLayout, group: String, entries: List<CatalogEntry>, ready: Int): PaperDialogBody {
        val stocked = entries.count { it.available >= it.view.minSubmissionQuantity }
        fun count(value: Int, color: TextColor) =
            light(value.toString(), if (value == 0) WARM_COLOR else color).decorate(TextDecoration.BOLD)
        return layout.facts(
            listOf(
                dialogText(group, "catalog.orders", "<#e8dfd2>Заказов") to count(entries.size, WHITE),
                dialogText(group, "catalog.stocked", "<#e8dfd2>Собрано") to count(stocked, TRADE_COLOR),
                dialogText(group, "catalog.ready", "<#e8dfd2>Можно сдать") to count(ready, SUCCESS_COLOR),
            ),
            metrics = true,
        )
    }

    private fun ResourceContractView.sameOrder(other: ResourceContractView): Boolean =
        id == other.id && group == other.group && itemKey == other.itemKey && windowStartsAt == other.windowStartsAt

    private fun handSummary(held: ItemStack, count: Int): Component = when {
        held.type.isAir || held.amount <= 0 -> dialogText("all", "hand.empty",
            "<#e8dfd2>Возьмите предмет в основную руку и повторите поиск.")
        PaperContractItems.keyOf(held) == null -> dialogText("all", "hand.modified",
            "<#e8dfd2>Этот предмет не подходит.\nВозьмите товар без переименования и других изменений.")
        else -> dialogText("all", if (count == 0) "hand.no-match" else "hand.summary",
            if (count == 0) "<item>\n<#e8dfd2>Сейчас на этот предмет нет заказов."
            else "<item> <#e8dfd2>· подходящих заказов — <orders>\nВыберите заказ, чтобы узнать условия и место сдачи.",
            "item" to held.itemMeta.run {
                (customName() ?: if (hasItemName()) itemName() else Component.translatable(held.type.translationKey()))
                    .colorIfAbsent(WHITE)
            },
            "orders" to light(count.toString(), TRADE_COLOR),
        )
    }

    private fun catalogEntries(player: Player, group: String, now: Long, held: ItemStack? = null): List<CatalogEntry> {
        if (held != null && (held.type.isAir || held.amount <= 0)) return emptyList()
        val originAllowed = mutableMapOf<String, Boolean>()
        val orders = ContractsManager.currentPlayerViews(
            player.uniqueId,
            group.takeUnless { it == "all" },
            now = now,
            policy = ContractRankPolicyResolver.resolve(player),
        )
        return (if (held == null) orders else PaperContractItems.matchingOrders(held, orders)).asSequence()
            .filter { it.contract.status != ContractStatus.EXPIRED.label }
            .map { view ->
                val available = PaperContractItems.countMatching(player, view.contract.itemKey)
                val selection = ContractQuantitySelector.select(view, available)
                CatalogEntry(
                    view,
                    available,
                    selection,
                    ContractBookAvailability.resolve(
                        view,
                        available,
                        originAllowed.getOrPut(view.contract.group) {
                            ContractOriginGate.canSubmit(player, view.contract.group)
                        },
                        now = now,
                    ),
                )
            }
            .filter { it.availability.isCatalogVisible() }
            .sortedBy { entry -> when (entry.availability) {
                ContractBookAvailability.READY -> 0
                ContractBookAvailability.ORIGIN_REQUIRED -> 1
                else -> 2
            } }
            .toList()
    }

    internal fun buyerName(group: String): String = dialogPlain(group, "speaker", groupName(group), legacyPath = true)

    private fun orderLabel(layout: ContractBookLayout, entry: CatalogEntry): Component {
        val group = entry.view.contract.group
        val buyer = buyerName(group)
        val end = if (entry.availability in INSPECT_ONLY) light("[Недоступно] ›", WHITE)
            else price(entry.view.playerPayoutMinorPerUnit).append(light("/шт. ›", WHITE))
        return layout.order(group, light(plainName(entry.view), WHITE), light(buyer, sourceColor(group)), end)
    }

    private fun inventoryAmount(view: ResourceContractPlayerView, amount: Int): String =
        if (PaperContractItems.available(view.contract.itemKey)) "$amount шт." else "Проверка на спавне"

    private fun orderTooltip(entry: CatalogEntry): Component {
        val selection = entry.selection
        val status = if (entry.availability == ContractBookAvailability.ITEMS_MISSING) {
            dialogText(
                entry.view.contract.group,
                "catalog.items-missing",
                "<#ff6b61>Не хватает: <missing> шт.",
                "missing" to light((selection.minimum - entry.available).coerceAtLeast(0).toString(), ERROR_COLOR),
            )
        } else availabilityComponent(entry.view.contract.group, entry.availability)
        return tooltip(
            light(plainName(entry.view), WHITE),
            availabilityComponent(entry.view.contract.group, ContractBookAvailability.ORIGIN_REQUIRED),
            null,
            light("В инвентаре: ${inventoryAmount(entry.view, entry.available)}", BODY_COLOR),
            if (selection.canSubmit) light("Можно сдать: ${selection.minimum}–${selection.maximum} шт.", SUCCESS_COLOR)
            else light("Минимум: ${selection.minimum} шт.", WARM_COLOR),
            status.takeUnless { entry.availability == ContractBookAvailability.ORIGIN_REQUIRED },
            null,
            light("Цена за штуку: ", BODY_COLOR).append(price(entry.view.playerPayoutMinorPerUnit)),
            light("Сдано всего: ${entry.view.contract.acceptedQuantity} / ${entry.view.contract.targetQuantity} шт.", BODY_COLOR),
            light("Вы сдали: ${entry.view.playerAcceptedQuantity} шт.", BODY_COLOR),
            light("Приём до: ${formatDeadline(entry.view.contract.windowEndsAt)}", PAGE_COLOR),
        )
    }

    private fun showDetail(
        player: Player,
        browseGroup: String,
        contractId: String,
        requestedQuantity: Int?,
        notice: Component? = null,
    ) {
        val view = currentView(player, contractId) ?: return showList(player, browseGroup, 0)
        val group = view.contract.group
        if (ContractOriginGate.canSubmit(player, group)) {
            NpcContractDepositGui.open(player, group)
            return
        }
        val available = PaperContractItems.countMatching(player, view.contract.itemKey)
        val selection = ContractQuantitySelector.select(view, available, requestedQuantity)
        val originAllowed = ContractOriginGate.canSubmit(player, group)
        val availability = ContractBookAvailability.resolve(view, available, originAllowed)
        val status = tracking?.status(player, view)
        val trackingTarget = trackingTarget(view, selection)
        val canTrack = tracking != null && trackingTarget != null
        var selectedForReopen = selection.selected.takeIf { selection.canSubmit } ?: requestedQuantity
        val layout = ContractBookLayout(player)
        val title = light(plainName(view), sourceColor(group)).decorate(TextDecoration.BOLD)
        val rows = listOf(
            dialogText(group, "labels.price", "<#e8dfd2>Цена за штуку") to price(view.playerPayoutMinorPerUnit),
            dialogText(group, "labels.inventory", "<#e8dfd2>В инвентаре") to light(inventoryAmount(view, available), WHITE),
            dialogText(
                group,
                if (selection.canSubmit) "labels.batch" else "labels.minimum",
                if (selection.canSubmit) "<#e8dfd2>Можно сдать" else "<#e8dfd2>Минимум для сдачи",
            ) to if (selection.canSubmit) {
                light("${selection.minimum}–${selection.maximum} шт.", SUCCESS_COLOR)
            } else light("${selection.minimum} шт.", ERROR_COLOR),
            dialogText(group, "labels.personal-left", "<#e8dfd2>Личный лимит") to light("${view.playerRemainingQuantity} шт.", WHITE),
            dialogText(group, "labels.deadline", "<#e8dfd2>Приём до") to light(formatDeadline(view.contract.windowEndsAt), PAGE_COLOR),
        )
        val location = if (!originAllowed) availabilityComponent(group, ContractBookAvailability.ORIGIN_REQUIRED) else dialogText(
            group, "detail.intro", "<#e8dfd2>Выберите количество ползунком. Точная выплата появится после проверки условий.",
        )
        val purpose = deskMenuHint(group, layout) ?: dialogText(group, "detail.purpose", "<#e8dfd2>Ресурсы для поселения.")
        val restriction = when (availability) {
            ContractBookAvailability.READY, ContractBookAvailability.ORIGIN_REQUIRED -> null
            else -> availabilityComponent(group, availability)
        }
        val buttons = mutableListOf<PaperDialogButton>()
        if (availability == ContractBookAvailability.ORIGIN_REQUIRED || availability == ContractBookAvailability.ITEMS_MISSING) {
            routeButton(player, layout, group, valid = {
                val fresh = currentView(player, contractId)
                fresh != null && fresh.contract.sameOrder(view.contract) &&
                    fresh.playerPayoutMinorPerUnit == view.playerPayoutMinorPerUnit &&
                    ContractBookAvailability.resolve(fresh, PaperContractItems.countMatching(player, fresh.contract.itemKey),
                        originAllowed = false) == availability
            }, refresh = { showDetail(player, browseGroup, contractId, selectedForReopen, offersChanged()) })?.let(buttons::add)
        }
        if (availability == ContractBookAvailability.READY) buttons += layout.icon(PaperDialogButton(
            action("continue"),
            dialogText(group, "buttons.continue", "<#f4d87a>Проверить сдачу ›"),
            tooltip(dialogText(group, "detail.continue-tooltip", "<#e8dfd2>Проверить выбранное количество и точную выплату.")),
            width = ACTION_WIDTH,
        ) { context ->
            val value = context.number(QUANTITY_INPUT)
            ContractDialogRules.quantity(value, selection)?.let { selectedForReopen = it }
            prepareConfirmation(context.player, browseGroup, contractId, value)
        }, ContractBookLayout.CONFIRM)
        if (status != null || canTrack) buttons += layout.icon(PaperDialogButton(
            action("tracking"),
            if (status != null) dialogText(group, "buttons.tracked", "<#9bd48d>✔ Отслеживается")
            else dialogText(group, "buttons.track", "<#ffffff>○ Отслеживать"),
            if (status != null) tooltip(
                light(if (PaperContractItems.available(view.contract.itemKey)) "Цель: ${status.currentQuantity}/${status.targetQuantity} шт."
                    else "Цель: ${status.targetQuantity} шт.", SUCCESS_COLOR),
                dialogText(group, "tracking.stop-tooltip", "<#e8dfd2>Нажмите, чтобы перестать отслеживать."),
            ) else tooltip(
                light("Цель: $trackingTarget шт.", WHITE),
                dialogText(group, "tracking.start-tooltip", "<#e8dfd2>Показывать прогресс сбора в HUD."),
            ),
            width = ACTION_WIDTH,
        ) { context ->
            val value = context.number(QUANTITY_INPUT)
            ContractDialogRules.quantity(value, selection)?.let { selectedForReopen = it }
            toggleTracking(context.player, browseGroup, contractId, value)
        }, ContractBookLayout.TRACK)
        val screen = PaperDialogScreen(
            id = "contracts.detail",
            title = layout.heading(title),
            externalTitle = title,
            body = listOf(layout.detail(rows, location, purpose, restriction, notice)),
            numberInputs = if (selection.canSubmit && (canTrack || availability == ContractBookAvailability.READY)) listOf(PaperDialogNumberRangeInput(
                id = QUANTITY_INPUT,
                label = dialogText(group, "detail.quantity-label", "<#ffffff>Количество"),
                start = selection.minimum.toFloat(),
                end = selection.maximum.toFloat(),
                initial = selection.selected.toFloat(),
                step = 1f,
                width = BODY_WIDTH,
                labelFormat = "%s: %s",
            )) else emptyList(),
            buttons = buttons,
            columns = 1,
        )
        showDialog(player, screen) { showDetail(player, browseGroup, contractId, selectedForReopen) }
    }

    private fun prepareConfirmation(player: Player, browseGroup: String, contractId: String, rawQuantity: Float?) {
        val view = currentView(player, contractId) ?: return showList(player, browseGroup, 0)
        val available = PaperContractItems.countMatching(player, view.contract.itemKey)
        val selection = ContractQuantitySelector.select(view, available)
        val quantity = ContractDialogRules.quantity(rawQuantity, selection)
            ?: return showDetail(player, browseGroup, contractId, null,
                dialogText(view.contract.group, "detail.changed", "<#ff6b61>Инвентарь или условия изменились. Выберите количество ещё раз."))
        val exactSelection = ContractQuantitySelector.select(view, available, quantity)
        val availability = ContractBookAvailability.resolve(
            view,
            available,
            ContractOriginGate.canSubmit(player, view.contract.group),
        )
        if (!exactSelection.canSubmit || exactSelection.selected != quantity || availability != ContractBookAvailability.READY) {
            return showDetail(player, browseGroup, contractId, null, availabilityComponent(view.contract.group, availability))
        }
        val quote = ContractsManager.quote(player, contractId, quantity)
            ?: return showDetail(player, browseGroup, contractId, quantity,
                dialogText(view.contract.group, "detail.changed", "<#ff6b61>Инвентарь или условия изменились. Выберите количество ещё раз."))
        showConfirmation(player, browseGroup, view, available, quote)
    }

    private fun showConfirmation(
        player: Player,
        browseGroup: String,
        view: ResourceContractPlayerView,
        available: Int,
        quote: ContractSubmissionQuote,
    ) {
        val group = view.contract.group
        val layout = ContractBookLayout(player)
        val rows = listOf(
            dialogText(group, "labels.resource", "<#e8dfd2>Ресурс") to light(plainName(view), WHITE),
            dialogText(group, "labels.selected", "<#e8dfd2>Сдать") to light("${quote.quantity} шт.", WHITE),
            dialogText(group, "labels.inventory-after", "<#e8dfd2>В инвентаре после") to light("${available - quote.quantity} шт.", WHITE),
            dialogText(group, "labels.payout", "<#e8dfd2>Выплата") to price(quote.payoutMinor),
            dialogText(group, "labels.personal-after", "<#e8dfd2>Ваш остаток лимита") to
                light("${(view.playerRemainingQuantity - quote.quantity).coerceAtLeast(0)} шт.", WHITE),
        )
        val screen = PaperDialogScreen(
            id = "contracts.confirm",
            title = dialogText(group, "confirm.title", "<#f4d87a><bold>Подтверждение сдачи"),
            body = listOf(
                PaperDialogBody(dialogText(group, "confirm.intro", "<#e8dfd2>Проверьте точное количество и выплату. Перед сдачей условия будут сверены ещё раз."), BODY_WIDTH),
                layout.facts(rows),
            ),
            buttons = listOf(layout.icon(PaperDialogButton(
                action("submit"),
                dialogText(
                    group,
                    "buttons.submit",
                    "<#9bd48d>Сдать <quantity> шт. · <payout><#ffffff>💰",
                    "quantity" to light(quote.quantity.toString(), SUCCESS_COLOR),
                    "payout" to light(formatContractMoney(quote.payoutMinor).replace('.', ','), TRADE_COLOR),
                ),
                tooltip(dialogText(group, "confirm.submit-tooltip", "<#e8dfd2>Предметы и выплата будут обработаны одной защищённой операцией.")),
                width = BODY_WIDTH,
            ) { submitConfirmed(it.player, browseGroup, quote) }, ContractBookLayout.CONFIRM)),
            columns = 1,
        )
        showDialog(player, screen) {
            prepareConfirmation(player, browseGroup, quote.contractId, quote.quantity.toFloat())
        }
    }

    private fun submitConfirmed(player: Player, browseGroup: String, shown: ContractSubmissionQuote) {
        val view = currentView(player, shown.contractId)
            ?: return showList(player, browseGroup, 0)
        val group = view.contract.group
        val available = PaperContractItems.countMatching(player, view.contract.itemKey)
        val current = if (available >= shown.quantity && ContractOriginGate.canSubmit(player, group)) {
            ContractsManager.quote(player, shown.contractId, shown.quantity)
        } else null
        if (current == null || !ContractDialogRules.sameQuote(shown, current)) {
            return showDetail(player, browseGroup, shown.contractId, null,
                dialogText(group, "detail.changed", "<#ff6b61>Инвентарь или условия изменились. Выберите количество ещё раз."))
        }
        submit(player, group, current, browseGroup)
    }

    private fun toggleTracking(
        player: Player,
        browseGroup: String,
        contractId: String,
        rawQuantity: Float?,
    ) {
        val active = tasks ?: return
        val runtime = tracking ?: return showDetail(player, browseGroup, contractId, null)
        val view = currentView(player, contractId) ?: return showList(player, browseGroup, 0)
        val selection = ContractQuantitySelector.select(view, PaperContractItems.countMatching(player, view.contract.itemKey))
        val currentStatus = runtime.status(player, view)
        val quantity = ContractDialogRules.quantity(rawQuantity, selection)
        val target = trackingTarget(view, selection, quantity)
        if (currentStatus == null && target == null) return showDetail(player, browseGroup, contractId, null)
        val change = runCatching {
            if (currentStatus != null) runtime.clear(player) else runtime.toggle(player, view, requireNotNull(target))
        }.getOrElse {
            player.sendActionBar(message("all", "tracking.failure", "<yellow>Не удалось сохранить цель. Попробуйте ещё раз."))
            return showDetail(player, browseGroup, contractId, selection.selected)
        }
        val generation = beginAsync(player)
        showProcessing(player, "tracking")
        change.whenCompleteSync(active) { _, failure ->
            if (!player.isOnline) {
                finishAsync(player, generation)
                return@whenCompleteSync
            }
            if (!finishAsync(player, generation)) return@whenCompleteSync
            if (failure != null) {
                player.sendActionBar(message("all", "tracking.failure", "<yellow>Не удалось сохранить цель. Попробуйте ещё раз."))
            }
            showDetail(
                player,
                browseGroup,
                contractId,
                selection.selected,
                dialogText(view.contract.group, if (failure == null) "tracking.saved" else "tracking.failed",
                    if (failure == null) "<#9bd48d>Цель отслеживания обновлена." else "<#ff6b61>Не удалось сохранить цель. Попробуйте ещё раз."),
            )
        }
    }

    private fun trackingTarget(
        view: ResourceContractPlayerView,
        selection: ContractQuantitySelection,
        requested: Int? = null,
    ): Long? {
        val preferred = requested?.toLong()
            ?: selection.selected.takeIf { selection.canSubmit }?.toLong()
            ?: (PaperContractItems.material(view.contract.itemKey)?.maxStackSize ?: 64).toLong()
        val now = System.currentTimeMillis()
        if (tracking == null || !PaperContractItems.available(view.contract.itemKey) ||
            now !in view.contract.windowStartsAt until view.contract.windowEndsAt ||
            view.contract.status != ContractStatus.OPEN.label) return null
        return runCatching { ContractTrackingLogic.targetQuantity(view, preferred) }.getOrNull()
    }

    private fun currentView(player: Player, contractId: String): ResourceContractPlayerView? =
        ContractsManager.currentPlayerViews(
            player.uniqueId,
            policy = ContractRankPolicyResolver.resolve(player),
        ).firstOrNull { it.contract.id == contractId }

    private fun groupName(group: String): String = boardString(group, "name", when (group) {
        "all" -> "Все заказы"
        "forge_orders" -> "Кузница"
        "bank_orders" -> "Палата сделок"
        "guild_orders" -> "Гильдия"
        "food_orders" -> "Продукты для бара"
        "furniture_orders" -> "Мастерская"
        else -> "Заказы"
    })

    private fun submit(
        player: Player,
        group: String,
        quote: ContractSubmissionQuote,
        browseGroup: String = group,
    ) {
        if (!ContractOriginGate.canSubmit(player, group)) {
            return showDetail(player, browseGroup, quote.contractId, null,
                availabilityComponent(group, ContractBookAvailability.ORIGIN_REQUIRED))
        }
        val active = tasks ?: return
        player.sendActionBar(message(group, "messages.processing", "<gray>Проверяем ресурсы и запись в книге…"))
        val generation = beginAsync(player)
        showProcessing(player, "submission")
        ContractsManager.submit(player, quote).whenCompleteSync(active) { outcome, failure ->
            if (!player.isOnline) {
                finishAsync(player, generation)
                return@whenCompleteSync
            }
            if (failure != null || outcome == null) {
                player.sendMessage(
                    message(
                        group,
                        "messages.failure",
                        "<red>Заказ остановлен для проверки. <gray>Предметы повторно не сдавайте.",
                    ),
                )
                if (finishAsync(player, generation)) showResult(
                    player,
                    group,
                    "result.review-title",
                    "<#ff6b61><bold>Операция на проверке",
                    "result.review-body",
                    "<#ff6b61>Не повторяйте сдачу. Администратор должен проверить состояние операции.",
                )
                return@whenCompleteSync
            }
            player.sendMessage(ContractPlayerMessages.render(outcome, contractGuiConfig, group))
            if (!finishAsync(player, generation)) return@whenCompleteSync
            when (outcome) {
                is ContractSubmissionOutcome.Committed -> showDetail(
                    player,
                    browseGroup,
                    quote.contractId,
                    null,
                    dialogText(
                        group,
                        "result.committed",
                        "<#9bd48d>Сдано <quantity> шт. · получено <payout><#ffffff>💰",
                        "quantity" to light(outcome.receipt.quantity.toString(), SUCCESS_COLOR),
                        "payout" to light(formatContractMoney(outcome.receipt.payoutMinor), TRADE_COLOR),
                    ),
                )
                is ContractSubmissionOutcome.ManualReview, is ContractSubmissionOutcome.Unavailable -> showResult(
                    player,
                    group,
                    "result.review-title",
                    "<#ff6b61><bold>Операция на проверке",
                    "result.review-body",
                    "<#ff6b61>Не повторяйте сдачу. Администратор должен проверить состояние операции.",
                )
                else -> showDetail(
                    player,
                    browseGroup,
                    quote.contractId,
                    null,
                    dialogText(group, "result.not-committed", "<#ff6b61>Заказ не принят. Условия и инвентарь обновлены."),
                )
            }
        }
    }

    private fun showProcessing(player: Player, operation: String) {
        val screen = PaperDialogScreen(
            id = "contracts.processing",
            title = dialogText("all", "processing.title", "<#f4d87a><bold>Проверяем условия"),
            body = listOf(PaperDialogBody(dialogText(
                "all",
                "processing.$operation",
                if (operation == "tracking") "<#e8dfd2>Сохраняем цель отслеживания…"
                else "<#e8dfd2>Проверяем предметы и записываем операцию. Не повторяйте сдачу.",
            ), BODY_WIDTH)),
            buttons = emptyList(),
        )
        showDialog(player, screen) { showProcessing(player, operation) }
    }

    private fun showResult(
        player: Player,
        group: String,
        titlePath: String,
        titleFallback: String,
        bodyPath: String,
        bodyFallback: String,
    ) {
        ContractsMenus.beginDialogFlow(player)
        val screen = PaperDialogScreen(
            id = "contracts.result",
            title = dialogText(group, titlePath, titleFallback),
            body = listOf(PaperDialogBody(dialogText(group, bodyPath, bodyFallback), BODY_WIDTH)),
            buttons = emptyList(),
        )
        showDialog(player, screen) { showResult(player, group, titlePath, titleFallback, bodyPath, bodyFallback) }
    }

    private fun showDialog(player: Player, screen: PaperDialogScreen, reopen: () -> Unit) =
        ContractsMenus.openDialog(player, screen, reopen = reopen, onDismiss = { invalidateGeneration(player) })

    private fun beginAsync(player: Player): UUID =
        UUID.randomUUID().also { asyncGenerations[player.uniqueId] = it }

    private fun finishAsync(player: Player, generation: UUID): Boolean {
        if (asyncGenerations[player.uniqueId] != generation) return false
        asyncGenerations.remove(player.uniqueId)
        return true
    }

    private fun invalidateGeneration(player: Player) {
        asyncGenerations.remove(player.uniqueId)
    }

    private fun availabilityComponent(group: String, availability: ContractBookAvailability): Component {
        val value = dialogPlain(
            group,
            "availability.${availability.messageKey}",
            availability.fallback,
            legacyPath = true,
        )
        val color = when (availability) {
            ContractBookAvailability.READY, ContractBookAvailability.COMPLETED -> SUCCESS_COLOR
            ContractBookAvailability.ORIGIN_REQUIRED, ContractBookAvailability.NOT_STARTED,
            ContractBookAvailability.CLOSED -> WARM_COLOR
            else -> ERROR_COLOR
        }
        return light(value, color)
    }

    private fun dialogText(
        group: String,
        path: String,
        fallback: String,
        vararg tags: Pair<String, Component>,
    ): Component {
        val configPath = "dialog.$path"
        return localizedContractsText(
            messagePath = configPath,
            configuredText = boardString(group, configPath, fallback),
            fallback = fallback,
            values = tags.toMap(),
        ).decoration(TextDecoration.ITALIC, false)
    }

    private fun dialogPlain(group: String, path: String, fallback: String, legacyPath: Boolean = false): String {
        val configPath = if (legacyPath) path else "dialog.$path"
        return PlainTextComponentSerializer.plainText().serialize(TextUtils.mm(boardString(group, configPath, fallback))).trim()
    }

    private fun tooltip(vararg lines: Component?): Component {
        var result = Component.newline()
        var blank = false
        lines.forEach { line ->
            if (line == null && blank) return@forEach
            blank = line == null
            if (line != null) result = result.append(line)
            result = result.append(Component.newline())
        }
        return result
    }

    private fun plainName(view: ResourceContractPlayerView): String =
        PlainTextComponentSerializer.plainText().serialize(TextUtils.mm(view.contract.displayName, true)).trim().ifBlank { "Заказ" }

    private fun light(value: String, color: TextColor = BODY_COLOR): Component =
        Component.text(value, color).decoration(TextDecoration.ITALIC, false)

    private fun price(amountMinor: Long): Component =
        light(formatContractMoney(amountMinor).replace('.', ','), TRADE_COLOR).append(light("💰", WHITE))

    private fun sourceColor(group: String): TextColor = when (group) {
        "bank_orders" -> TRADE_COLOR
        "forge_orders" -> ACTIVITY_COLOR
        "guild_orders" -> PROGRESSION_COLOR
        "furniture_orders" -> ACTIVITY_COLOR
        "all" -> WHITE
        else -> WARM_COLOR
    }

    private fun action(value: String): PaperDialogActionId = PaperDialogActionId.of("contracts_$value")

    private fun message(group: String, path: String, fallback: String): Component =
        localizedContractsText(path, boardString(group, path, fallback), fallback)

    private fun boardString(group: String, path: String, fallback: String): String =
        contractGuiConfig.string("boards.$group.$path", contractGuiConfig.string("defaults.$path", fallback))

    private fun formatDeadline(timestamp: Long): String = formatContractDeadline(timestamp)

    private val QUANTITY_INPUT = PaperDialogInputId.of("quantity")
    private const val PAGE_SIZE = 6
    private const val BODY_WIDTH = ContractBookLayout.WIDTH
    private const val ACTION_WIDTH = 186
    private const val BUYER_ACTION_WIDTH = 216
    private const val HALF_BUTTON_WIDTH = 150
    private val SOURCES = listOf("bank_orders", "forge_orders", "guild_orders", "food_orders", "furniture_orders", "all")
    private val WHITE = TextColor.color(0xFFFFFF)
    private val BODY_COLOR = TextColor.color(0xE8DFD2)
    private val WARM_COLOR = TextColor.color(0xD7B486)
    private val TRADE_COLOR = TextColor.color(0xF4D87A)
    private val ACTIVITY_COLOR = TextColor.color(0xFFB277)
    private val PROGRESSION_COLOR = TextColor.color(0xC4ABFF)
    private val PAGE_COLOR = TextColor.color(0x92BED8)
    private val SUCCESS_COLOR = TextColor.color(0x9BD48D)
    private val ERROR_COLOR = TextColor.color(0xFF6B61)
}

private val CONTRACT_DEADLINE_FORMAT =
    DateTimeFormatter.ofPattern("EEEE, HH:mm", java.util.Locale.forLanguageTag("ru-RU"))
        .withZone(ZoneId.of("Europe/Moscow"))

/** Contract windows are end-exclusive, so present the final accepting minute. */
internal fun formatContractDeadline(windowEndsAt: Long): String =
    ru.arc.contracts.api.ArcContractPresentation.formatDeadline(windowEndsAt)

internal object ContractDialogRules {
    fun quantity(value: Float?, selection: ContractQuantitySelection): Int? {
        if (value == null || !value.isFinite() || !selection.canSubmit) return null
        val quantity = value.toInt()
        return quantity.takeIf { value == quantity.toFloat() && quantity in selection.minimum..selection.maximum }
    }

    fun sameQuote(expected: ContractSubmissionQuote, current: ContractSubmissionQuote): Boolean =
        expected.contractId == current.contractId &&
            expected.windowStartsAt == current.windowStartsAt &&
            expected.playerId == current.playerId &&
            expected.quantity == current.quantity &&
            expected.payoutMinor == current.payoutMinor &&
            expected.expectedRevision == current.expectedRevision
}

object ContractPlayerMessages {
    fun render(outcome: ContractSubmissionOutcome, config: Config, group: String): Component =
        when (outcome) {
            is ContractSubmissionOutcome.Committed ->
                message(
                    config,
                    "messages.committed",
                    group,
                    "<gold><speaker> <dark_gray>» <green>Заказ принят. <gray>Сдано <white><quantity><gray>, выплата <gold><payout><white>💰</white><gray>.",
                    "quantity" to outcome.receipt.quantity,
                    "payout" to formatContractMoney(outcome.receipt.payoutMinor),
                )
            is ContractSubmissionOutcome.Duplicate ->
                message(
                    config,
                    "messages.duplicate",
                    group,
                    "<gold><speaker> <dark_gray>» <yellow>Эта сдача уже учтена. <gray>Повторной выплаты не было.",
                )
            is ContractSubmissionOutcome.Rejected ->
                message(
                    config,
                    "messages.rejected",
                    group,
                    "<gold><speaker> <dark_gray>» <yellow>Заказ не принят: <gray><reason>.",
                    "reason" to rejection(config, group, outcome.reason),
                )
            is ContractSubmissionOutcome.Cancelled ->
                message(
                    config,
                    "messages.cancelled",
                    group,
                    "<gold><speaker> <dark_gray>» <yellow>Инвентарь изменился. <gray>Предметы и деньги не менялись.",
                )
            is ContractSubmissionOutcome.Refunded ->
                message(
                    config,
                    "messages.refunded",
                    group,
                    "<gold><speaker> <dark_gray>» <yellow>Выплата не прошла. <gray>Сданные предметы возвращены.",
                )
            is ContractSubmissionOutcome.ManualReview -> reviewReceipt(config, group, outcome.submissionId)
            is ContractSubmissionOutcome.Unavailable -> reviewReceipt(config, group, outcome.submissionId)
        }

    private fun reviewReceipt(config: Config, group: String, id: String): Component =
        message(config, "messages.review-receipt", group,
            "<#ffb277>Не удалось подтвердить сдачу. Не повторяйте её.\n" +
                "  <#e8dfd2>Нажмите, чтобы скопировать номер для поддержки.\n  <#92bed8><number>",
            "number" to id,
        ).clickEvent(ClickEvent.copyToClipboard(id))

    private fun rejection(config: Config, group: String, reason: SubmissionRejection): String =
        config.string(
            "boards.$group.messages.rejections.${reason.label}",
            config.string(
                "defaults.messages.rejections.${reason.label}",
                when (reason) {
                    SubmissionRejection.INVALID_REQUEST -> "неверные параметры"
                    SubmissionRejection.CONTRACT_NOT_OPEN -> "заказ сейчас закрыт"
                    SubmissionRejection.WINDOW_MISMATCH -> "период заказа изменился"
                    SubmissionRejection.STALE_STATE -> "состояние заказа изменилось"
                    SubmissionRejection.QUANTITY_EXHAUSTED -> "нужный объём уже собран"
                    SubmissionRejection.BUDGET_EXHAUSTED -> "бюджет заказа исчерпан"
                    SubmissionRejection.PLAYER_CAP_REACHED -> "ваш лимит исчерпан"
                    SubmissionRejection.CONTRIBUTOR_LIMIT_REACHED -> "достигнут лимит участников"
                    SubmissionRejection.BELOW_MINIMUM -> "количество меньше минимальной партии"
                    SubmissionRejection.PROJECT_STAGE_LOCKED -> "этот этап ещё не открыт"
                    SubmissionRejection.INVENTORY_UNAVAILABLE -> "не хватает подходящих предметов для сдачи"
                    SubmissionRejection.JOURNAL_CAPACITY_REACHED -> "журнал операций временно заполнен"
                    SubmissionRejection.SUBMISSION_IN_PROGRESS -> "предыдущая сдача ещё обрабатывается"
                },
            ),
        )

    private fun message(
        config: Config,
        path: String,
        group: String,
        fallback: String,
        vararg tags: Pair<String, Any>,
    ): Component {
        val values = buildMap {
            put("speaker", TextUtils.mm(config.string("boards.$group.speaker", "Приёмщик")))
            tags.forEach { (name, value) -> put(name, Component.text(value.toString())) }
        }
        return localizedContractsText(
            messagePath = path,
            configuredText = config.string("boards.$group.$path", config.string("defaults.$path", fallback)),
            fallback = fallback,
            values = values,
        )
    }

}
