package ru.arc.contracts

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.paper.display.PacketDisplay
import ru.arc.paper.display.PacketDisplayAudienceGroup
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.menu.DialogTextLayout
import java.util.UUID

/** Passenger-local centre above the head. All parts scale around this point, including the tail and item. */
internal enum class DeskBubbleLayout(
    val scale: Float = 1f,
    val centreY: Float = 2f,
    val billboard: Display.Billboard = Display.Billboard.FIXED,
) {
    STANDARD,
    TURNING(billboard = Display.Billboard.VERTICAL),
    COMPACT(.42f, .84f);

    val sightRadius = 1.8 * scale
}

/** A sheet shares its carrier and orientation. Only the viewers returned by [setPages] may see it. */
internal class ContractRequestBubble(
    private val displays: PaperPacketDisplays,
    anchor: Location,
    private val audience: PacketDisplayAudienceGroup,
    private val carrier: LivingEntity,
    private val layout: DeskBubbleLayout = DeskBubbleLayout.STANDARD,
) : AutoCloseable {
    private val origin = anchor.clone().apply { pitch = 0f }
    private var passengerOrigin = Vector()
    private val parts = mutableSetOf<PacketDisplay>()
    private var headings = emptyMap<Title, Layer<PacketTextDisplay>>()
    private var items = emptyMap<String, Layer<PacketItemDisplay>>()
    private var snapshot = emptyMap<List<String>, Map<UUID, String>>()
    private var viewers = emptySet<UUID>()
    private var closed = false

    val icons get() = items.size

    private data class Title(val message: TextComponent, val inline: Boolean, val scale: Float)
    private class Layer<D : PacketDisplay>(val display: D, var viewers: Set<UUID>) {
        val hidden = mutableSetOf<UUID>()
    }

    /** Empty keys mean speech only. Missing models suppress that entire page and are retried. */
    fun setPages(pages: Map<List<String>, Map<UUID, String>>, preview: (String) -> ItemStack?): Set<UUID> {
        if (closed) return emptySet()
        try {
            // Villagers use the native passenger point at full height. Core copies this offset.
            if (carrier !is Player && carrier.height != passengerOrigin.y) {
                passengerOrigin = Vector(0.0, carrier.height, 0.0)
                parts.forEach { it.attachTo(carrier, passengerOrigin) }
            }
            if (pages == snapshot) return viewers
            val active = mutableSetOf<UUID>()
            val lines = linkedMapOf<Title, MutableSet<UUID>>()
            val speech = mutableMapOf<String, Title>()
            val requests = mutableMapOf<String, Title>()
            val stock = linkedMapOf<String, Set<UUID>>()
            val models = mutableMapOf<String, ItemStack>()
            val accepted = linkedMapOf<List<String>, Map<UUID, String>>()
            for ((keys, recipients) in pages) {
                if (recipients.isEmpty()) continue
                require(keys.size <= 1) { "A desk line accepts one inline item" }
                val key = keys.singleOrNull()
                if (key != null) {
                    // A model can move to another audience while its old handle changes in place.
                    // Take its copy before either setter runs. Stable handles need no copy.
                    val old = items[key]
                    if (old == null) models[key] = preview(key) ?: continue
                    else if (old.viewers != recipients.keys) models[key] = old.display.itemStack
                }
                val page = recipients.toMap()
                accepted[keys.toList()] = page
                if (key != null) stock[key] = page.keys
                val titles = if (key == null) speech else requests
                for ((id, line) in page) {
                    require(active.add(id)) { "A viewer cannot receive two desk lines" }
                    val title = titles.getOrPut(line) { title(line, key != null) }
                    lines.getOrPut(title) { mutableSetOf() }.add(id)
                }
            }
            if (active.isEmpty()) {
                clear()
                return emptySet()
            }
            if (parts.isEmpty()) sheet()
            headings = reconcile(headings, lines, { title ->
                displays.spawnText(origin, title.message).apply {
                    place(titlePose(title), restricted = true)
                    backgroundColor = CLEAR
                }
            }) { label, old, next ->
                if (old.message != next.message) label.text(next.message)
                if (old.scale != next.scale || old.inline != next.inline) label.transformation = titlePose(next)
            }
            items = reconcile(items, stock, { key ->
                displays.spawnItem(origin, models.getValue(key)).apply {
                    place(pose(ICON_X, 0f, .018f, ICON_SIZE, ICON_SIZE, icon = true), restricted = true)
                    itemDisplayTransform = ItemDisplay.ItemDisplayTransform.GUI
                }
            }) { icon, _, key -> icon.itemStack = models.getValue(key) }
            snapshot = accepted
            viewers = active
            return viewers
        } catch (failure: Exception) {
            clear()
            throw failure
        }
    }

    private fun <K, D : PacketDisplay> reconcile(
        current: Map<K, Layer<D>>,
        wanted: Map<K, Set<UUID>>,
        create: (K) -> D,
        change: (D, K, K) -> Unit,
    ): Map<K, Layer<D>> {
        // A line or item often moves from one visitor to the next on consecutive beats.
        // Reserve handles for unchanged audiences before reassigning identical content.
        val byAudience = current.entries.associateBy { it.value.viewers }
        val spare = current.toMutableMap()
        for (ids in wanted.values) byAudience[ids]?.let { spare.remove(it.key) }
        val next = wanted.mapValues { (key, ids) ->
            val previous = byAudience[ids]
            if (previous != null) {
                if (previous.key != key) change(previous.value.display, previous.key, key)
                return@mapValues previous.value
            }
            val same = spare.remove(key)
            if (same != null && updateAccess(same, ids)) return@mapValues same
            val display = create(key)
            same?.let { retire(it.display) }
            ids.forEach(display::showTo)
            Layer(display, ids)
        }
        spare.values.forEach { retire(it.display) }
        return next
    }

    private fun updateAccess(layer: Layer<*>, ids: Set<UUID>): Boolean {
        if (layer.viewers == ids) return true
        // hideFrom retains a UUID until showTo or remove. Keep this history bounded on long-lived lines.
        val leaving = layer.viewers - ids
        layer.hidden.removeAll(ids)
        layer.hidden.addAll(leaving)
        if (layer.hidden.size > MAX_REVOKED) return false
        leaving.forEach(layer.display::hideFrom)
        (ids - layer.viewers).forEach(layer.display::showTo)
        layer.viewers = ids
        return true
    }

    private fun retire(display: PacketDisplay) {
        parts.remove(display)
        display.remove()
    }

    private fun title(line: String, inline: Boolean): Title {
        // A regular face keeps the one-pixel counters in ш, щ, ж and ф open.
        val message = Component.text(line, if (inline) REQUEST_INK else INK)
        val limit = if (inline) MAX_ITEM_LINE_WIDTH else MAX_LINE_WIDTH
        val width = if (line.isBlank() || line.any(Char::isISOControl)) null else DialogTextLayout.naturalWidth(message)
        if (width == null || width !in 1..limit) return if (inline) DEFAULT_REQUEST else DEFAULT_GREETING
        val span = if (inline) 71.2f else 108f
        return Title(message, inline, minOf(2.25f, span / width))
    }

    private fun titlePose(title: Title): Transformation {
        // At 40 px/block, the 1.78 block caption, .16 gap and .72 model share one centre.
        val height = (title.scale * 1.20f).coerceIn(1.38f, 2.40f)
        val centre = if (title.inline) -.44f else 0f
        return pose(centre - title.scale / 80f, -height * 5.5f / 40f, .012f, title.scale, height)
    }

    private fun sheet() {
        // Two crossed bands cut steps into a single dark rim. The pale face also backs dark items.
        band(3.40f, .89f, -.024f, EDGE)
        band(3.11f, .80f, -.008f, PAPER)
        band(3.31f, .60f, 0f, PAPER)
        displays.spawnText(origin, TAIL).apply {
            place(pose(.07f - 3.85f / 80f, -.805f, -.012f, 3.85f, 2f))
            isShadowed = true
            backgroundColor = CLEAR
        }
    }

    private fun band(width: Float, height: Float, depth: Float, color: Color) {
        // A space has a 5 × 10 px backdrop at 40 px/block, centred half a pixel to the right.
        displays.spawnText(origin, Component.space()).apply {
            place(pose(-width / 10f, -height / 2f, depth, width * 8f, height * 4f))
            backgroundColor = color
        }
    }

    private fun PacketDisplay.place(transform: Transformation, restricted: Boolean = false) {
        parts += this
        if (restricted) isVisibleByDefault = false
        audienceGroup = audience
        // The client turns the whole local transform around the shared passenger point, including offsets.
        billboard = layout.billboard
        brightness = Display.Brightness(15, 15)
        viewRange = .5f
        transformation = transform
        if (carrier is Player) attachTo(carrier) else attachTo(carrier, passengerOrigin)
    }

    private fun pose(x: Float, y: Float, z: Float, width: Float, height: Float, icon: Boolean = false) =
        Transformation(
            Vector3f(x, y, z).mul(layout.scale).add(0f, layout.centreY, 0f),
            Quaternionf(),
            Vector3f(width, height, if (icon) .02f else 1f).mul(layout.scale),
            // Cancel ItemDisplay's native Y half-turn. Keep each item's own GUI pose.
            if (icon) Quaternionf(0f, 1f, 0f, 0f) else Quaternionf(),
        )

    private fun clear() {
        parts.forEach { it.remove() }
        parts.clear()
        headings = emptyMap()
        items = emptyMap()
        snapshot = emptyMap()
        viewers = emptySet()
    }

    override fun close() {
        closed = true
        clear()
    }

    companion object {
        const val MAX_LINE_WIDTH = 108
        const val MAX_ITEM_LINE_WIDTH = 70
        private const val MAX_REVOKED = 32
        private const val ICON_X = .97f
        private const val ICON_SIZE = .72f
        private val EDGE = Color.fromRGB(0x452C2C)
        private val PAPER = Color.fromRGB(0xFFEBC3)
        private val CLEAR = Color.fromARGB(0)
        private val INK = TextColor.color(0x382124)
        private val REQUEST_INK = TextColor.color(0x723619)
        private val DEFAULT_REQUEST = Title(Component.text("Куплю", REQUEST_INK), true, 2.225f)
        private val DEFAULT_GREETING = Title(Component.text("Здравствуй!", INK), false, 1.7f)
        private val TAIL = Component.text("▼", TextColor.color(PAPER.asRGB()), TextDecoration.ITALIC)
    }
}
