package ru.arc.contracts

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.`object`.ObjectContents
import net.kyori.adventure.text.`object`.PlayerHeadObjectContents
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import ru.arc.config.Config
import ru.arc.paper.menu.DialogTables
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogBody
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogNavigation
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.player.PaperOfflinePlayerData
import ru.arc.util.TextUtils
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** The inventory remains the deposit surface; this dialog only reads committed contributions. */
internal object ContractWeeklyLeaderboardGui {
    const val PAGE_SIZE = 8
    private const val WIDTH = 320
    private val dateFormat = DateTimeFormatter.ofPattern("dd.MM").withZone(ZoneId.of("Europe/Moscow"))
    private var cache: ContractWeeklyLeaderboardCache? = null
    private lateinit var config: Config

    data class Loaded(val leaderboard: ContractWeeklyLeaderboard, val page: Int, val names: Map<UUID, String?>) {
        val pages: Int get() = ((leaderboard.entries.size + PAGE_SIZE - 1) / PAGE_SIZE).coerceAtLeast(1)
        val entries get() = leaderboard.entries.subList(page * PAGE_SIZE,
            minOf((page + 1) * PAGE_SIZE, leaderboard.entries.size))

        /** Native lookups are limited to visible rows. A texture is optional and never fetched here. */
        fun player(entry: ContractWeeklyLeaderboard.Entry, reserve: ((Component) -> Component)? = null): Component {
            val id = entry.uuid() ?: return Component.text(entry.playerId.take(8))
            val online = Bukkit.getPlayer(id)
            val name = (online?.name ?: names[id])?.takeIf { it.length in 1..16 && it.none(Char::isISOControl) }
            val head = ObjectContents.playerHead().id(id).hat(true)
            if (name != null && name.all { it in '!'..'~' }) head.name(name)
            online?.playerProfile?.properties?.firstOrNull { it.name == "textures" }?.let {
                head.profileProperty(PlayerHeadObjectContents.property(it.name, it.value, it.signature))
            }
            val icon = Component.`object`(head.build()).color(NamedTextColor.WHITE)
            return Component.empty().append(reserve?.invoke(icon) ?: icon).append(Component.space())
                .append(Component.text(name ?: entry.playerId.take(8)))
        }
    }

    fun start(configuration: Config, playerData: PaperOfflinePlayerData) {
        shutdown()
        config = configuration
        cache = ContractWeeklyLeaderboardCache({ previous -> load(playerData, previous) }).also {
            if (ContractsManager.storesReady()) it.start()
        }
    }

    fun shutdown() {
        cache?.close()
        cache = null
    }

    fun current() = cache?.current() ?: ContractWeeklyLeaderboardCache.Current()

    private fun ContractWeeklyLeaderboard.Entry.uuid(): UUID? = try {
        UUID.fromString(playerId)
    } catch (_: IllegalArgumentException) { null }

    /** All pages share one name index. Retry missing names, never carry names across weeks. */
    internal fun load(playerData: PaperOfflinePlayerData, previous: Loaded?): CompletableFuture<Loaded> =
        ContractsManager.withWeeklyLeaderboard { leaderboard ->
            val known = previous?.takeIf { it.leaderboard.weekStartsAt == leaderboard.weekStartsAt }?.names.orEmpty()
            val names = mutableMapOf<UUID, String?>()
            var failures = 0
            leaderboard.entries.asSequence().mapNotNull { it.uuid() }.chunked(32).forEach { batch ->
                currentCoroutineContext().ensureActive()
                val missing = batch.filter { id ->
                    val name = known[id]
                    if (name != null) names[id] = name
                    name == null
                }
                if (missing.isNotEmpty()) {
                    val resolved = playerData.names(missing)
                    names.putAll(resolved.names)
                    failures += resolved.failures.size
                }
            }
            if (failures != 0) ContractsRuntime.logWarning("Contract leaderboard could not read $failures offline player name(s)")
            Loaded(leaderboard, 0, names)
        }

    fun open(player: Player, group: String, deskPage: Int) {
        ContractsMenus.beginDialogFlow(player)
        show(player, group, deskPage, 0)
    }

    private fun show(player: Player, group: String, deskPage: Int, requestedPage: Int) {
        if (cache == null) return
        val current = current()
        val page = current.loaded?.let { it.copy(page = requestedPage.coerceIn(0, it.pages - 1)) }
        ContractsMenus.openDialog(player, screen(player, group, deskPage, requestedPage, page, current.failed),
            reopen = { show(player, group, deskPage, requestedPage) })
    }

    internal fun screen(
        player: Player,
        group: String,
        deskPage: Int,
        requestedPage: Int,
        loaded: Loaded?,
        failed: Boolean,
    ): PaperDialogScreen {
        val layout = ContractBookLayout(player)
        val body = mutableListOf<PaperDialogBody>()
        if (loaded == null) {
            body += layout.panel(text(if (failed) "failed" else "loading",
                if (failed) "<#ff6b61>Не удалось загрузить топ. Повторим через 5 минут."
                else "<#e8dfd2>Собираем первые итоги недели."))
        } else {
            val start = loaded.leaderboard.weekStartsAt
            var period = text("period", "<#e8dfd2><start>–<end> · страница <page>/<pages>",
                "start" to Component.text(dateFormat.format(Instant.ofEpochMilli(start))),
                "end" to Component.text(dateFormat.format(Instant.ofEpochMilli(start + ContractRotation.WEEK_MILLIS - 1))),
                "page" to Component.text(loaded.page + 1), "pages" to Component.text(loaded.pages))
            if (loaded.leaderboard.incompleteContracts.isNotEmpty()) period = period.append(Component.newline())
                .append(text("incomplete", "<#ffb277>Часть сдач ещё проверяется."))
            if (failed) period = period.append(Component.newline())
                .append(text("stale", "<#ffb277>Не удалось обновить топ. Показаны прошлые итоги этой недели."))
            body += PaperDialogBody(period, WIDTH)
            body += if (loaded.entries.isEmpty()) layout.panel(text("empty", "<#e8dfd2>Пока нет подтверждённых сдач."))
                else table(player, loaded, layout.packed)
        }
        val buttons = mutableListOf(PaperDialogButton(
            action("desk"), text("back", "<#ffffff>‹ К сдаче товаров"),
            text("back-tooltip", "<#e8dfd2>Вернуться к этому столу контрактов."), width = 158,
            closeDialogBeforeAction = true,
        ) {
            if (ContractOriginGate.canSubmit(player, group)) NpcContractDepositGui.open(player, group, deskPage)
            else player.sendActionBar(TextUtils.mm(config.string("desk.unavailable", "<#ff9f0f>Снова обратитесь к NPC, чтобы сдать товары.")))
        })
        buttons += layout.icon(PaperDialogButton(
            action("refresh"), text("refresh", "<#ffffff>Обновить топ"),
            text("refresh-tooltip", "<#e8dfd2>Показать последнюю сводку. Итоги обновляются раз в 5 минут."), width = 158,
        ) { show(player, group, deskPage, loaded?.page ?: requestedPage) }, ContractBookLayout.REFRESH)
        fun pageButton(previous: Boolean) = PaperDialogButton(
            action(if (previous) "previous" else "next"), Component.empty(), width = 158,
        ) { show(player, group, deskPage, requireNotNull(loaded).page + if (previous) -1 else 1) }.let { button ->
            if (previous) PaperDialogNavigation.previous(button, text("previous", "<#92bed8>Предыдущая страница"))
            else PaperDialogNavigation.next(button, text("next", "<#92bed8>Следующая страница"))
        }
        return PaperDialogNavigation.bottom(PaperDialogScreen(
            id = "contracts.weekly-top",
            title = text("title", "<#f4d87a><bold>Топ поставщиков недели"),
            body = body, buttons = buttons, columns = 2,
        ), if (loaded != null && loaded.page > 0) pageButton(true) else null,
            if (loaded != null && loaded.page + 1 < loaded.pages) pageButton(false) else null)
    }

    private fun table(viewer: Player, loaded: Loaded, packed: Boolean): PaperDialogBody {
        val heads = mutableMapOf<String, Component>()
        val rows = loaded.entries.mapIndexed { index, entry ->
            val rank = loaded.page * PAGE_SIZE + index + 1
            val placeColor = when (rank) {
                1 -> 0xFFD66E
                2 -> 0xDCE5ED
                3 -> 0xE2A176
                else -> 0x92BED8
            }
            val supplier = loaded.player(entry) { head ->
                if (!packed) head else {
                    val key = "supplier-$index"
                    heads[key] = head
                    DialogTextLayout.spacing.padding(8).insertion(key)
                }
            }
            val label = if (entry.playerId == viewer.uniqueId.toString()) supplier.color(TextColor.color(0x85DFC4)) else supplier
            listOf(
                text("place", "<#f4d87a><place>", "place" to Component.text(rank, TextColor.color(placeColor))),
                text("player", "<#ffffff><player>", "player" to label),
                text("quantity", "<#f4d87a><quantity>", "quantity" to Component.text(entry.quantity)),
            )
        }
        val headers = listOf(text("headers.place", "<#e8c383>№"), text("headers.player", "<#e8c383>Игрок"),
            text("headers.quantity", "<#e8c383>Сдано, шт."))
        if (!packed) return PaperDialogBody(Component.join(JoinConfiguration.newlines(), (listOf(headers) + rows).map {
            Component.join(JoinConfiguration.separator(Component.text("  ·  ")), it)
        }), WIDTH)
        // The layout engine measures text only. Replace each reserved native face advance
        // after measuring, preserving the panel, column alignment and real profile object.
        val panel = DialogTables.filledBody(rows, headers, WIDTH, listOf(1, 5, 3), DialogTables.PanelSkin.NAVY)
        fun restore(node: Component): Component = heads[node.insertion()] ?: node.children(node.children().map(::restore))
        return panel.copy(text = restore(panel.text))
    }

    private fun action(key: String) = PaperDialogActionId.of("weekly_top_$key")
    private fun text(key: String, fallback: String, vararg values: Pair<String, Component>): Component = TextUtils.mm(
        config.string("weekly-top.$key", fallback),
        TagResolver.resolver(values.map { (name, value) -> Placeholder.component(name, value) }),
    ).decoration(TextDecoration.ITALIC, false)
}
