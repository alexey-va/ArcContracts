package ru.arc.contracts

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.attribute.Attribute
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.util.BoundingBox
import org.bukkit.util.Vector
import org.junit.jupiter.api.Test
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.scene.PaperSpatialControls
import ru.arc.paper.scene.SceneAudience
import ru.arc.paper.scene.ScenePart
import ru.arc.paper.scene.SpatialControlController
import ru.arc.paper.scene.SpatialInputProfile
import ru.arc.paper.scene.SpatialSceneKey
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class ContractSpawnBoardTest {
    @Test
    fun `one example per buyer before filling spare positions and no duplicate fish`() {
        val forge = listOf("minecraft:coal", "minecraft:raw_iron", "minecraft:raw_copper", "minecraft:raw_gold")
        val food = listOf(PaperContractItems.ANY_RAW_FISH, "minecraft:cod", "minecraft:wheat")
        boardSamples(listOf(forge, emptyList(), food, listOf("minecraft:emerald"))) shouldBe
            listOf("minecraft:coal", "minecraft:cod", "minecraft:emerald", "minecraft:raw_iron")
        boardSamples(listOf(forge, listOf("minecraft:book"), listOf("minecraft:carrot"), food,
            listOf("arc:any_log"))) shouldBe listOf("minecraft:coal", "minecraft:book", "minecraft:carrot",
            "minecraft:cod", "arc:any_log")
        boardSamples(listOf(food)) shouldBe listOf("minecraft:cod", "minecraft:wheat")
        boardSamples(listOf(emptyList())) shouldBe emptyList()
    }

    @Test
    fun `icons cover each live sample once and the empty board keeps the title without stale items`() {
        MockBukkitTestRuntime.open().use { paper ->
            val world = paper.addSimpleWorld(ContractOriginGate.ORIGIN_WORLD)
            val items = listOf(Material.RAW_IRON, Material.EMERALD, Material.BONE, Material.WHEAT, Material.OAK_LOG).map { ItemStack(it) }
            for (count in 0..5) {
                val frame = ContractSpawnBoardLayout.frame(world, SceneAudience.Public(), items.take(count))
                val icons = frame.parts.filterIsInstance<ScenePart.Item<String>>()
                icons.map { it.item().type } shouldBe items.take(count).map { it.type }
                val title = frame.parts.single { it.key == "title" } as ScenePart.Text<String>
                PlainTextComponentSerializer.plainText().serialize(title.text) shouldBe "Сдать ресурсы"
                frame.parts.any { it.key == "empty" } shouldBe (count == 0)
                frame.parts.count { it.key.startsWith("paper-") } shouldBe count
                for (icon in icons) {
                    val transform = icon.pose.transformation()
                    (abs(transform.translation.x) + transform.scale.x / 2 < 1f) shouldBe true
                    (transform.translation.z - transform.scale.z / 2 > .115f) shouldBe true
                }
            }
        }
    }

    @Test
    fun `auction carpet reaches the entire face while distance walls misses and unloaded chunks reject input`() {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("ContractBoardTest")
            val world = mockk<World>(relaxed = true)
            val player = mockk<Player>(relaxed = true)
            every { world.uid } returns UUID(0, 1)
            every { world.minHeight } returns -64
            every { world.maxHeight } returns 320
            every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
            every { world.getBlockAt(any<Int>(), any<Int>(), any<Int>()).collisionShape.boundingBoxes } returns emptyList()
            var wall: BoundingBox? = null
            every { world.rayTraceBlocks(any(), any(), any(), any(), any(), any()) } answers {
                wall?.rayTrace(firstArg<Location>().toVector(), secondArg<Vector>(), thirdArg<Double>())
            }
            every { player.world } returns world
            every { player.isOnline } returns true
            every { player.isDead } returns false
            every { player.isChunkSent(any<Long>()) } returns true
            var reach = 3.0
            every { player.getAttribute(Attribute.ENTITY_INTERACTION_RANGE) } returns mockk { every { value } answers { reach } }
            val key = SpatialSceneKey("board")
            val frame = ContractSpawnBoardLayout.controls(world, SceneAudience.Public())
            frame.input shouldBe SpatialInputProfile.ENTITY_BOTH
            val controller = object : SpatialControlController<World, Unit>() {
                override fun current(player: Player, scene: SpatialSceneKey) = frame
                override fun activate(player: Player, scene: SpatialSceneKey, context: World, action: Unit) = Unit
            }
            PaperSpatialControls(plugin, mockk<PaperPacketDisplays>(relaxed = true), controller).use { controls ->
                controls.apply(key, frame)
                val center = frame.controls[1].planes.first().center()
                val yaw = Math.toRadians(center.yaw.toDouble())
                fun hit(x: Double = 0.0, y: Double = 0.0, distance: Double? = null): Boolean {
                    val eye = if (distance == null) Location(world, -51.5, 72.0625 + 1.62, -.5)
                    else center.clone().add(-sin(yaw) * distance, .22, cos(yaw) * distance)
                    val point = center.clone().add(x * cos(yaw), y, x * sin(yaw))
                    eye.direction = point.toVector().subtract(eye.toVector())
                    every { player.eyeLocation } returns eye
                    return controls.target(key, player) != null
                }
                for (x in listOf(-1.18, -.4, 0.0, .4, 1.18)) for (y in listOf(-.84, 0.0, .84)) {
                    hit(x, y) shouldBe true
                }
                hit(x = 1.24) shouldBe false
                hit(y = -.90) shouldBe false
                hit(distance = 3.12) shouldBe false
                reach = 5.0
                hit(distance = 3.12) shouldBe true
                hit(distance = 5.1) shouldBe false
                // Place the obstacle on the diagonal from the carpet to the centre of the board.
                val midpoint = center.clone().add(Location(world, -51.5, 72.0625 + 1.62, -.5)).multiply(.5)
                wall = BoundingBox.of(midpoint, .25, .6, .25)
                hit() shouldBe false
                wall = null
                hit() shouldBe true
                every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns false
                hit() shouldBe false
                controls.clear(key)
                controls.target(key, player) shouldBe null
            }
        }
    }
}
