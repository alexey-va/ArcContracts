package ru.arc.contracts

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status
import ru.arc.paper.menu.DialogDecoration
import ru.arc.paper.menu.DialogHeading
import ru.arc.paper.menu.DialogTables
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogBody
import ru.arc.paper.menu.PaperDialogButton

/** The proxy may already have applied the pack before this backend sees a status. */
internal class ContractBookLayout(player: Player) {
    private val theme = when (player.resourcePackStatus) {
        Status.SUCCESSFULLY_LOADED -> true
        null -> player.hasPermission("arc.apply-rp")
        else -> false
    }.let { if (it) DialogDecoration.library() else null }

    val packed get() = theme != null

    fun heading(title: Component): Component {
        if (theme == null) return title
        val text = listOf(DialogHeading.H2, DialogHeading.H3).firstNotNullOfOrNull { face ->
            face.apply(title).decoration(TextDecoration.BOLD, false)
                .takeIf { (DialogTextLayout.naturalWidth(it) ?: Int.MAX_VALUE) <= 240 }
        } ?: title
        val width = DialogTextLayout.naturalWidth(text) ?: return title
        if (width !in 1..240) return title
        val heading = if (width <= 128)
            theme.headingBody(text, minOf(248, width + 152), DialogDecoration.HeadingStyle.DIAMOND).text else text
        // The native header centers the title together with a 10 px gap and the 20 px warning button.
        return Component.empty().append(DialogTextLayout.spacing.padding(30)).append(heading)
    }

    fun panel(vararg lines: Component?): PaperDialogBody {
        val content = lines.filterNotNull()
        return if (theme == null) plain(content)
        else DialogTables.filledBody(content.map { listOf(it) }, null, WIDTH, listOf(1), DialogTables.PanelSkin.NAVY)
    }

    /** One native widget avoids a second set of insets that would push the tracking button below a 240 px viewport. */
    fun detail(rows: List<Pair<Component, Component>>, vararg lines: Component?): PaperDialogBody =
        PaperDialogBody(panel(*lines).text.append(Component.text("\n\n")).append(facts(rows).text), WIDTH)

    fun facts(rows: List<Pair<Component, Component>>, metrics: Boolean = false): PaperDialogBody {
        if (theme == null) return plain(rows.map { (label, value) -> label.append(Component.text("  ")).append(value) })
        return DialogTables.factsBody(
            rows, if (metrics) DialogTables.FactsLayout.METRICS else DialogTables.FactsLayout.ROWS,
            DialogTables.PanelSpec(DialogTables.PanelSkin.NAVY, WIDTH, if (metrics) 3 else 1, metrics),
        )
    }

    private fun plain(lines: List<Component>) = PaperDialogBody(Component.join(JoinConfiguration.newlines(), lines), WIDTH)

    fun icon(button: PaperDialogButton, point: Int): PaperDialogButton =
        theme?.iconButtonLabel(button.label, button.width, point)?.let { button.copy(label = it) } ?: button

    // Panel measurement only accepts resolved text. Keep the control legible without the pack.
    fun rightClick(): Component = if (theme == null) Component.text("ПКМ") else contractRightClickGlyph

    /** Wrap between offers so a count never lands alone at the start of the next row. */
    fun itemLines(items: List<Component>, separator: Component): List<Component> = buildList<Component> {
        for (item in items) {
            val combined = lastOrNull()?.append(separator)?.append(item)
            // filledBody reserves 10 px for the native widget and two 16 px insets.
            if (combined != null && (DialogTextLayout.naturalWidth(combined) ?: Int.MAX_VALUE) <= WIDTH - 42) {
                set(lastIndex, combined)
            } else add(item)
        }
    }

    /** A single hit target. The last coin stays aligned even when the unit price has cents. */
    fun order(group: String, name: Component, buyer: Component, end: Component): Component {
        fun plainLabel() = name.append(Component.text(" · ")).append(buyer).append(Component.text(" · ")).append(end)
        if (theme == null) return plainLabel()
        val nameWidth = DialogTextLayout.naturalWidth(name) ?: return plainLabel()
        val buyerWidth = DialogTextLayout.naturalWidth(buyer) ?: return plainLabel()
        val endWidth = DialogTextLayout.naturalWidth(end) ?: return plainLabel()
        val right = WIDTH - 10 - endWidth
        val left = DialogDecoration.BUTTON_TEXT_X
        if (left + nameWidth + 6 > right) return plainLabel()
        return theme.buttonLabel(WIDTH) {
            buttonIcon(sourceIcon(group))
            at(left, name, nameWidth)
            // A long override may need the buyer's space. The tooltip retains the full destination.
            val middle = minOf(BUYER_X, right - buyerWidth - 6)
            if (left + nameWidth + 6 <= middle) at(middle, buyer, buyerWidth)
            at(right, end, endWidth)
        }
    }

    companion object {
        const val WIDTH = 300
        private const val BUYER_X = 177
        const val SEARCH = 0xF9066
        const val REFRESH = 0xF9072
        const val PREVIOUS = 0xF9063
        const val NEXT = 0xF9064
        const val TRACK = 0xF9068
        const val CONFIRM = 0xF9060
        const val BOOK = 0x10A01C
        const val INVENTORY = 0x10A01E
        const val ROUTE = 0x10A011
        const val SPAWN = 0x10A003

        fun sourceIcon(group: String): Int = when (group) {
            "bank_orders" -> 0x10A013
            "forge_orders" -> 0x10A017
            "guild_orders" -> 0x10A012
            "food_orders" -> 0xE508
            "furniture_orders" -> 0x10A021
            else -> BOOK
        }
    }
}
