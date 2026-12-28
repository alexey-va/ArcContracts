package ru.arc.contracts

import io.kotest.matchers.shouldBe
import io.mockk.Called
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import net.citizensnpcs.api.npc.NPC
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.entity.Villager
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Vector3f
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.arc.paper.display.PacketDisplayAudienceGroup
import ru.arc.paper.display.PacketItemDisplay
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.menu.DialogTextLayout
import java.util.UUID
import kotlin.math.abs
import kotlin.math.tan

class ContractRequestBubbleTest {
    private val alex = UUID(0, 1)
    private val mira = UUID(0, 2)
    private val ben = UUID(0, 3)
    private val lee = UUID(0, 4)
    private val coal = listOf("minecraft:coal")
    private val iron = listOf("minecraft:raw_iron")
    private val speech = emptyList<String>()
    private val sheetParts = 4

    @Test
    fun `only Arthur scales the whole sheet around its centre including both kinds of caption and the item`() {
        val arthur = UUID.fromString("c46e56ea-96f7-4770-8f71-c9ed234ba01b")
        val mila = UUID.fromString("9b6b7f2c-65c1-458b-ad81-f77a7852943f")
        deskBubbleLayout(mila) shouldBe DeskBubbleLayout.TURNING
        for (other in listOf(
            "e4daaf8c-a028-4e7e-9ba6-d762160b93a9", // Grigory
            "e9792fe9-a43c-41fd-bdb9-d18d579ce211", // Mateo
        )) deskBubbleLayout(UUID.fromString(other)) shouldBe DeskBubbleLayout.STANDARD
        val pages = mapOf(coal to mapOf(alex to "В палату бы"), speech to mapOf(mira to "Сверим по книге?"))
        fun poses(stage: Stage) = with(stage) {
            bubble.setPages(pages) { sample } shouldBe setOf(alex, mira)
            transforms.size shouldBe sheetParts + 2
            transforms + itemTransforms.single()
        }
        val standard = poses(Stage())
        val compact = poses(Stage(deskBubbleLayout(arthur)))
        (abs(standard.first().scale.x / 8 - 3.40f) < .001f) shouldBe true
        (abs(standard.last().translation.y - 2f) < .001f) shouldBe true
        for ((full, small) in standard.zip(compact)) {
            val position = Vector3f(full.translation).sub(0f, 2f, 0f).mul(.42f).add(0f, .84f, 0f)
            (small.translation.distance(position) < .001f) shouldBe true
            (small.scale.distance(Vector3f(full.scale).mul(.42f)) < .001f) shouldBe true
            small.rightRotation shouldBe full.rightRotation
        }
    }

    @Test
    fun `Arthur's sheet fits under the lintel above his name at the travel point and on approach`() {
        with(Stage(DeskBubbleLayout.COMPACT)) {
            bubble.setPages(mapOf(speech to mapOf(alex to "Дай найду печать."))) { error("no item") }
            val rim = transforms.first()
            val halfWidth = rim.scale.x / 16
            val top = 72.0 + 1.8 + rim.translation.y + rim.scale.y / 4
            (top < 75.0) shouldBe true
            (halfWidth * 2 in 1.35f..1.46f) shouldBe true
            for (distance in listOf(2.0, 3.14, 4.0)) {
                // Level view from y=73.62, 70-degree vertical FOV. The post starts at x=-57, z=14.
                val depth = distance - rim.translation.z
                (top - 73.62 < depth * tan(Math.toRadians(35.0))) shouldBe true
                (halfWidth * (distance - 1.5) / depth < .5) shouldBe true
            }
            val tail = transforms[3]
            // The shadow reaches two native pixels above the tail origin. ARC draws the name at +.20.
            val shadow = tail.translation.y + tail.scale.y * 2 / 40
            val nameTop = .20f + .92f * 9 / 40
            (shadow - nameTop in 0.12f..0.16f) shouldBe true
            // Even the long aside keeps at least two screen pixels per font pixel at four blocks.
            (transforms.last().scale.y / 40 * 420 / (4 * tan(Math.toRadians(35.0))) >= 2) shouldBe true
        }
    }

    @Test
    fun `Mateo and player NPCs qualify and all villager layers ride at the current height`() {
        with(Stage()) {
            val npc = mockk<NPC> { every { isSpawned } returns true }
            val mateo = mockk<Villager>()
            for (actor in listOf<LivingEntity>(carrier, mateo)) {
                every { npc.entity } returns actor
                every { actor.isValid } returns true
                every { actor.isInvisible } returns false
                every { actor.world.name } returns ContractOriginGate.ORIGIN_WORLD
                deskActor(npc) shouldBe actor
            }
            every { mateo.height } returns 1.95
            val request = ContractRequestBubble(renderer, anchor, audience, checkNotNull(deskActor(npc)))
            val page = mapOf(coal to mapOf(alex to "Куплю"))
            request.setPages(page) { sample } shouldBe setOf(alex)
            every { mateo.height } returns 1.5
            request.setPages(page) { error("same model") }
            (labels + icons).size shouldBe sheetParts + 2
            for (part in labels + icons) verify(exactly = 1) {
                part.audienceGroup = audience
                part.attachTo(mateo, Vector(0.0, 1.95, 0.0))
                part.attachTo(mateo, Vector(0.0, 1.5, 0.0))
            }
            every { mateo.isInvisible } returns true
            deskActor(npc) shouldBe null
            every { npc.entity } returns mockk<LivingEntity>()
            deskActor(npc) shouldBe null
        }
    }

    @Test
    fun `the verb and model share the same centre and orientation as the frame and tail`() {
        for ((layout, mode) in listOf(
            DeskBubbleLayout.STANDARD to Display.Billboard.FIXED,
            DeskBubbleLayout.TURNING to Display.Billboard.VERTICAL,
        )) with(Stage(layout)) {
            bubble.setPages(mapOf(coal to mapOf(alex to "Кузнице бы"))) { sample } shouldBe setOf(alex)
            text.map { (it as TextComponent).content() } shouldBe listOf(" ", " ", " ", "▼", "Кузнице бы")
            anchor.pitch shouldBe -22f
            verify(exactly = 0) { carrier.location }
            for (part in labels + icons) verify(exactly = 1) {
                part.audienceGroup = audience
                part.billboard = mode
                part.attachTo(carrier)
            }
            val (rim, face, sides, tail) = transforms
            val title = transforms.last()
            val icon = icons.single()
            val width = checkNotNull(DialogTextLayout.naturalWidth(text.last()))
            width shouldBe 59
            val left = title.translation.x + title.scale.x / 80 - width * title.scale.x / 80
            val centreY = title.translation.y + title.scale.y * 5.5f / 40
            verify {
                icon.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.GUI
                icon.transformation = match {
                    abs(it.translation.x + it.scale.x / 2 + left) < .001f && abs(it.translation.y - centreY) < .001f &&
                        it.scale.x in 0.70f..0.76f && it.scale.y == it.scale.x && it.translation.z > it.scale.z / 2 &&
                        it.rightRotation.y == 1f
                }
            }
            // A vanilla space has a 5 × 10 px backdrop. The inset is equal on all four sides.
            val inset = (rim.scale.x - sides.scale.x) / 16
            (inset in 0.04f..0.05f) shouldBe true
            (abs((rim.scale.y - face.scale.y) / 8 - inset) < .001f) shouldBe true
            (face.scale.x < sides.scale.x && face.scale.y > sides.scale.y) shouldBe true
            (tail.translation.z > rim.translation.z && tail.translation.z < face.translation.z) shouldBe true
            (tail.translation.y + tail.scale.y * 9 / 40 > face.translation.y) shouldBe true
            (tail.translation.y + tail.scale.y * 3 / 40 < rim.translation.y) shouldBe true
            transforms.map { it.translation.z }.distinct().size shouldBe sheetParts + 1
            verify { labels[0].backgroundColor = Color.fromRGB(0x452C2C) }
            labels.slice(1..2).forEach { verify { it.backgroundColor = Color.fromRGB(0xFFEBC3) } }
            verify { labels[3].isShadowed = true }
            labels.takeLast(2).forEach { verify { it.backgroundColor = Color.fromARGB(0) } }
            bubble.close()
            for (part in labels + icons) verify(exactly = 1) { part.remove() }
            verify(exactly = 0) { audience.close() }
        }
    }

    @Test
    fun `two items can share one verb while the same item has two verbs and a bystander hears a private greeting`() {
        with(Stage()) {
            val pages = mapOf(
                coal to mapOf(alex to "Куплю", mira to "Ищу"),
                iron to mapOf(ben to "Куплю"),
                speech to mapOf(lee to "Эй, Ли!"),
            )
            bubble.setPages(pages) { sample } shouldBe setOf(alex, mira, ben, lee)
            bubble.icons shouldBe 2
            labels.size shouldBe sheetParts + 3
            val (buy, seek, greet) = labels.drop(sheetParts)
            val (first, second) = icons
            for (part in labels.drop(sheetParts) + icons) verify(exactly = 1) { part.isVisibleByDefault = false }
            verifyOrder {
                buy.isVisibleByDefault = false
                buy.showTo(alex)
                buy.showTo(ben)
                seek.showTo(mira)
                greet.showTo(lee)
                first.isVisibleByDefault = false
                first.showTo(alex)
                first.showTo(mira)
                second.showTo(ben)
            }
            verify(exactly = 1) { greet.showTo(any<UUID>()); seek.showTo(any<UUID>()); second.showTo(any<UUID>()) }
            verify(exactly = 2) { buy.showTo(any<UUID>()); first.showTo(any<UUID>()) }
            verify { greet.transformation = match { abs(it.translation.x + it.scale.x / 80) < .001f } }
            for (part in labels + icons) clearMocks(part, answers = false)
            bubble.setPages(pages.toList().reversed().toMap()) { error("unexpected preview") }
            for (part in labels + icons) verify { part wasNot Called }
        }
    }

    @Test
    fun `a hand change updates only the item and switching to speech retains the sheet and title id`() {
        with(Stage()) {
            val other = mockk<ItemStack>()
            fun page(keys: List<String>, line: String = "Куплю") = mapOf(keys to mapOf(alex to line))
            bubble.setPages(page(coal)) { sample }
            val icon = icons.single()
            val title = labels.last()
            for (part in labels + icons) clearMocks(part, answers = false)
            bubble.setPages(page(iron)) { other }
            verify(exactly = 1) { icon.itemStack = other }
            for (part in labels) verify { part wasNot Called }
            bubble.setPages(page(iron, "Ищу")) { error("same model") }
            verify(exactly = 1) { title.text(match { (it as TextComponent).content() == "Ищу" }) }
            bubble.setPages(page(speech, "Ищу")) { error("speech has no model") }
            verify(exactly = 1) { icon.remove() }
            verify(exactly = 1) { title.transformation = match { abs(it.translation.x + it.scale.x / 80) < .001f } }
            bubble.icons shouldBe 0
            labels.size shouldBe sheetParts + 1
            icons.size shouldBe 1
            for (part in labels.take(sheetParts)) verify { part wasNot Called }
        }
    }

    @Test
    fun `two visitors one offer apart keep their own handles when the same words and goods move between them`() {
        with(Stage()) {
            val ore = mockk<ItemStack>()
            val gold = listOf("minecraft:raw_gold")
            val nugget = mockk<ItemStack>()
            bubble.setPages(mapOf(coal to mapOf(alex to "Куплю"), iron to mapOf(mira to "Ищу"))) {
                if (it == coal.single()) sample else ore
            }
            val (first, second) = labels.drop(sheetParts)
            val (a, b) = icons
            for (part in labels + icons) clearMocks(part, answers = false)
            bubble.setPages(mapOf(iron to mapOf(alex to "Ищу"), gold to mapOf(mira to "Мне бы"))) {
                it shouldBe gold.single()
                nugget
            }
            labels.size shouldBe sheetParts + 2
            icons.size shouldBe 2
            verify(exactly = 1) {
                first.text(match { (it as TextComponent).content() == "Ищу" })
                second.text(match { (it as TextComponent).content() == "Мне бы" })
                a.itemStack = ore
                b.itemStack = nugget
            }
            // Read both previous models before either setter can overwrite its source.
            bubble.setPages(mapOf(gold to mapOf(alex to "Мне бы"), iron to mapOf(mira to "Ищу"))) {
                error("both models are already present")
            }
            verify(exactly = 1) { a.itemStack = nugget; b.itemStack = ore }
            for (part in labels + icons) verify(exactly = 0) {
                part.remove()
                part.showTo(any<UUID>())
                part.hideFrom(any<UUID>())
            }
        }
    }

    @Test
    fun `a late arrival gets the old offer on a new handle while the first visitor gets a private line`() {
        with(Stage()) {
            bubble.setPages(mapOf(coal to mapOf(alex to "Куплю"))) { sample }
            val first = labels.last()
            val item = icons.single()
            bubble.setPages(mapOf(coal to mapOf(mira to "Куплю"), speech to mapOf(alex to "Эй, Алекс!"))) {
                error("same model")
            }
            val second = labels.last()
            labels.size shouldBe sheetParts + 2
            icons.size shouldBe 1
            verify(exactly = 1) {
                first.text(match { (it as TextComponent).content() == "Эй, Алекс!" })
                second.showTo(mira)
                item.hideFrom(alex)
                item.showTo(mira)
            }
            verify(exactly = 0) { first.showTo(mira); second.showTo(alex); first.remove(); item.remove() }
        }
    }

    @Test
    fun `shared content survives audience changes but a new viewer never receives an old nickname`() {
        with(Stage()) {
            val line = "Чей тут ящик?"
            val first = mutableMapOf(alex to "Привет, GrocerMC!", mira to line, ben to line)
            val pages = { buyer: UUID -> mapOf(speech to first, coal to mapOf(buyer to "Куплю")) }
            bubble.setPages(pages(lee)) { sample }
            val (private, shared) = labels.drop(sheetParts)
            val item = icons.single()
            first.remove(ben)
            first[lee] = line
            bubble.setPages(pages(ben)) { error("same model") }
            verifyOrder { shared.hideFrom(ben); shared.showTo(lee); item.hideFrom(lee); item.showTo(ben) }
            verify(exactly = 1) { shared.showTo(mira); private.showTo(alex) }
            val bob = UUID(0, 5)
            first.remove(alex)
            first[bob] = "Эй, Боб!"
            bubble.setPages(pages(ben)) { error("same model") }
            labels.size shouldBe sheetParts + 4
            verify(exactly = 1) { private.remove() }
            verify(exactly = 0) { private.showTo(bob); private.text(any()); shared.remove(); item.remove() }
            verifyOrder { labels.last().isVisibleByDefault = false; labels.last().showTo(bob) }
        }
    }

    @Test
    fun `unavailable previews omit just those viewers retry and never turn a missing item into speech`() {
        with(Stage()) {
            val pages = mapOf(coal to mapOf(alex to "Куплю"), speech to mapOf(mira to "Чей тут ящик?"))
            bubble.setPages(pages) { null } shouldBe setOf(mira)
            bubble.icons shouldBe 0
            labels.size shouldBe sheetParts + 1
            verify(exactly = 0) { labels.last().showTo(alex) }
            bubble.setPages(pages) { sample } shouldBe setOf(alex, mira)
            bubble.icons shouldBe 1
            labels.size shouldBe sheetParts + 2
            val absent = mapOf(iron to mapOf(ben to "Ищу"))
            bubble.setPages(absent) { null } shouldBe emptySet()
            bubble.icons shouldBe 0
            for (part in labels + icons) verify(exactly = 1) { part.remove() }
            bubble.setPages(absent) { sample } shouldBe setOf(ben)
            bubble.icons shouldBe 1
        }
    }

    @Test
    fun `narrow lowercase strokes stay open without changing the model or the sheet`() {
        with(Stage()) {
            val page = { phrase: String -> mapOf(coal to mapOf(alex to phrase)) }
            bubble.setPages(page("Ещё ищу")) { sample }
            val heading = text.last() as TextComponent
            heading.content() shouldBe "Ещё ищу"
            heading.hasDecoration(TextDecoration.BOLD) shouldBe false
            val width = checkNotNull(DialogTextLayout.naturalWidth(heading))
            val pose = transforms.last()
            (abs(width * pose.scale.x - 71.2f) < .001f) shouldBe true
            (pose.scale.y / pose.scale.x in 1.0f..1.25f) shouldBe true
            val icon = icons.single()
            clearMocks(icon, *labels.take(sheetParts).toTypedArray(), answers = false)
            for (phrase in listOf("Куплю", "Возьму", "Как раз ищу", "Ещё ищу")) {
                bubble.setPages(page(phrase)) { error("same item") }
            }
            transforms.last().scale shouldBe pose.scale
            transforms.last().translation shouldBe pose.translation
            for (part in labels.take(sheetParts) + icon) verify { part wasNot Called }
        }
    }

    @Test
    fun `every desk phrase is shown verbatim with open counters and near-square glyphs`() {
        val groups = listOf("forge_orders", "bank_orders", "guild_orders", "food_orders", "custom")
        for (inline in listOf(false, true)) with(Stage()) {
            val phrases = buildSet {
                for (group in groups) for (supplied in listOf(true, false)) for (i in 0L..8L) {
                    if (inline) {
                        add(requestVerb(group, i))
                        add(heldRequest(i, supplied))
                    } else add(deskAside(group, supplied, i, "GrocerMC", 0))
                }
            }.toList()
            val viewers = phrases.mapIndexed { i, line -> UUID(0, i.toLong()) to line }.toMap()
            bubble.setPages(mapOf((if (inline) coal else speech) to viewers)) { sample }
            text.drop(sheetParts).map { (it as TextComponent).content() } shouldBe phrases
            text.drop(sheetParts).forEachIndexed { index, label ->
                label.hasDecoration(TextDecoration.BOLD) shouldBe false
                val width = checkNotNull(DialogTextLayout.naturalWidth(label))
                val pose = transforms[sheetParts + index]
                val span = if (inline) 71.2f else 108f
                (abs(width * pose.scale.x - span) < .001f) shouldBe true
                (pose.scale.y / pose.scale.x in 1.0f..1.38f) shouldBe true
                (pose.scale.x >= 1f) shouldBe true
            }
        }
    }

    @Test
    fun `both width budgets enforce a single literal line`() {
        with(Stage()) {
            val edge = "Щ".repeat(12)
            DialogTextLayout.naturalWidth(Component.text(edge)) shouldBe ContractRequestBubble.MAX_LINE_WIDTH
            fun offer(keys: List<String>, line: String) = bubble.setPages(mapOf(keys to mapOf(alex to line))) { sample }
            offer(speech, edge)
            val label = labels.last()
            (text.last() as TextComponent).content() shouldBe edge
            for (invalid in listOf(edge + "!", "Эй!\nПодходи!", "   ", "\uD83C\uDF4E")) {
                offer(speech, invalid)
                offer(speech, edge)
            }
            verify(exactly = 4) { label.text(match { (it as TextComponent).content() == "Здравствуй!" }) }
            offer(coal, "Неси сюда")
            offer(coal, "Щ".repeat(8))
            verify { label.text(match { (it as TextComponent).content() == "Неси сюда" }) }
            verify { label.text(match { (it as TextComponent).content() == "Куплю" }) }
        }
    }

    @Test
    fun `repeat visits retain stable handles while distinct departed viewers have bounded history`() {
        with(Stage()) {
            fun refresh(visitor: UUID) {
                bubble.setPages(mapOf(coal to mapOf(alex to "Ищу", visitor to "Ищу"), speech to mapOf(mira to "Привет!"))) { sample }
            }
            repeat(80) { refresh(if (it % 2 == 0) ben else lee) }
            icons.size shouldBe 1
            labels.size shouldBe sheetParts + 2
            for (n in 10L..48L) refresh(UUID(0, n))
            icons.size shouldBe 2
            labels.size shouldBe sheetParts + 3
            val stable = labels[sheetParts + 1]
            verify(exactly = 1) { stable.showTo(mira) }
            for (part in labels.take(sheetParts) + stable) verify(exactly = 0) { part.remove() }
            for (part in listOf(labels[sheetParts], icons.first())) verify(exactly = 1) { part.remove() }
        }
    }

    @Test
    fun `failure rolls back even partially created handles and close does not close the borrowed group`() {
        with(Stage()) {
            val second = mockk<ItemStack>()
            every { renderer.spawnItem(upright, second) } throws IllegalStateException("missing model")
            assertThrows(IllegalStateException::class.java) {
                bubble.setPages(mapOf(coal to mapOf(alex to "Куплю"), iron to mapOf(mira to "Ищу"))) {
                    if (it == coal.single()) sample else second
                }
            }
            labels.size shouldBe sheetParts + 2
            icons.size shouldBe 1
            bubble.icons shouldBe 0
            bubble.close()
            bubble.close()
            for (part in labels + icons) verify(exactly = 1) { part.remove() }
            verify(exactly = 0) { audience.close() }
        }
    }

    @Test
    fun `an empty snapshot withdraws all parts and a closed desk cannot reopen`() {
        with(Stage()) {
            val page = mapOf(coal to mapOf(alex to "Ищу"))
            bubble.setPages(page) { sample }
            bubble.setPages(emptyMap()) { error("no stock") } shouldBe emptySet()
            bubble.icons shouldBe 0
            for (part in labels + icons) verify(exactly = 1) { part.remove() }
            bubble.setPages(page) { sample }
            bubble.close()
            bubble.setPages(page) { error("closed") } shouldBe emptySet()
            labels.size shouldBe 2 * (sheetParts + 1)
            for (part in labels + icons) verify(exactly = 1) { part.remove() }
        }
    }

    @Test
    fun `conflicting views and multi-item lines fail closed`() {
        with(Stage()) {
            val line = mapOf(alex to "Куплю")
            bubble.setPages(mapOf(coal to line)) { sample }
            assertThrows(IllegalArgumentException::class.java) {
                bubble.setPages(mapOf(coal to line, iron to line)) { sample }
            }
            for (part in labels + icons) verify(exactly = 1) { part.remove() }
            assertThrows(IllegalArgumentException::class.java) {
                bubble.setPages(mapOf((coal + iron) to line)) { sample }
            }
        }
    }

    private class Stage(layout: DeskBubbleLayout = DeskBubbleLayout.STANDARD) {
        val renderer = mockk<PaperPacketDisplays>()
        val anchor = Location(null, 10.0, 72.0, 15.0, 60.923325f, -22f)
        val upright = anchor.clone().apply { pitch = 0f }
        val audience = mockk<PacketDisplayAudienceGroup>()
        val carrier = mockk<Player>()
        val sample = mockk<ItemStack>()
        val text = mutableListOf<Component>()
        val labels = mutableListOf<PacketTextDisplay>()
        val transforms = mutableListOf<Transformation>()
        val icons = mutableListOf<PacketItemDisplay>()
        val itemTransforms = mutableListOf<Transformation>()
        val bubble = ContractRequestBubble(renderer, anchor, audience, carrier, layout)

        init {
            every { renderer.spawnText(upright, capture(text)) } answers {
                mockk<PacketTextDisplay>(relaxUnitFun = true).also { display ->
                    labels.add(display)
                    every { display.transformation = capture(transforms) } returns Unit
                }
            }
            every { renderer.spawnItem(upright, any()) } answers {
                var model = secondArg<ItemStack>()
                mockk<PacketItemDisplay>(relaxUnitFun = true).also { display ->
                    icons.add(display)
                    every { display.transformation = capture(itemTransforms) } returns Unit
                    every { display.itemStack } answers { model }
                    every { display.itemStack = any() } answers { model = firstArg() }
                }
            }
        }
    }
}
