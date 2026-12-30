package ru.arc.contracts

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3d
import org.joml.Vector3f
import ru.arc.paper.display.DisplayOrientedVolume
import ru.arc.paper.scene.SceneAudience
import ru.arc.paper.scene.SceneDisplayStyle
import ru.arc.paper.scene.SceneFrame
import ru.arc.paper.scene.ScenePart
import ru.arc.paper.scene.ScenePose
import ru.arc.paper.scene.SceneTextStyle
import ru.arc.paper.scene.SpatialControl
import ru.arc.paper.scene.SpatialControlFrame
import ru.arc.paper.scene.SpatialHitPlane
import ru.arc.paper.scene.SpatialInputProfile
import ru.arc.paper.scene.SpatialNativeTarget
import ru.arc.paper.scene.SpatialReach
import ru.arc.paper.scene.SpatialSceneScope

/** Just inside the auction hall, beside the north doorpost facing the red carpet. */
internal object ContractSpawnBoardLayout {
    const val SLOTS = 5
    private const val X = -52.25
    private const val Y = 72.0
    private const val Z = -2.40
    private const val WIDTH = 2.4
    private const val BASE = .54
    private const val TOP = 2.26
    private const val RANGE = 20.0
    val volume = DisplayOrientedVolume(
        Vector3d(X, Y + TOP / 2, Z), Vector3d(1.0, 0.0, 0.0), Vector3d(0.0, 1.0, 0.0),
        Vector3d(0.0, 0.0, 1.0), Vector3d(WIDTH / 2, TOP / 2, .2),
    )

    fun nearby(player: Player): Boolean {
        val dx = player.x - X
        val dy = player.y - Y
        val dz = player.z - Z
        return dx * dx + dy * dy + dz * dz <= RANGE * RANGE
    }

    fun controls(world: World, audience: SceneAudience): SpatialControlFrame<World, Unit> {
        val height = TOP - BASE
        val column = WIDTH / 3
        // Native targets are square in X/Z. Three narrow columns avoid catching the path in front.
        // The real faces, not a carrier's near edge, determine reach and line of sight.
        val panels = List(3) { index ->
            val x = (index - 1) * column
            fun at(y: Double, z: Double) = Location(world, X + x, Y + y, Z + z)
            SpatialControl(
                "orders-$index", Unit,
                listOf(.115, -.075).map { depth -> SpatialHitPlane(at(BASE + height / 2, depth), column, height) },
                SpatialNativeTarget(at(BASE, .02), .84f, height.toFloat()),
            )
        }
        return SpatialControlFrame(
            world, audience, SpatialSceneScope.World, panels, SpatialInputProfile.ENTITY_BOTH,
            SpatialReach.NativeInteraction, clearanceFootprints = listOf(volume),
        )
    }

    fun frame(world: World, audience: SceneAudience, items: List<ItemStack>): SceneFrame<String> {
        val anchor = Location(world, X, Y, Z)
        val parts = mutableListOf<ScenePart<String>>()
        val wood = SceneDisplayStyle(viewRange = (RANGE / 64).toFloat(), brightness = Display.Brightness(12, 12))
        val ink = wood.copy(brightness = Display.Brightness(15, 15))
        val lettering = SceneTextStyle(background = Color.fromARGB(0), shadowed = true)
        fun pose(x: Float, y: Float, z: Float, w: Float, h: Float, d: Float, icon: Boolean = false) =
            ScenePose(anchor, Transformation(Vector3f(x, y, z), Quaternionf(), Vector3f(w, h, d),
                if (icon) Quaternionf(0f, 1f, 0f, 0f) else Quaternionf()))

        fun block(id: String, material: Material, x: Float, bottom: Float, z: Float, w: Float, h: Float, d: Float) {
            parts += ScenePart.Block(id, pose(x - w / 2, bottom, z - d / 2, w, h, d), wood, material.createBlockData())
        }
        fun line(id: String, text: Component, y: Float, scale: Float, widthScale: Float = scale) {
            // TextDisplay's baseline is relative to the bottom, at 40 native pixels per block.
            parts += ScenePart.Text(id, pose(-widthScale / 80, y - scale * 5.5f / 40, .1f, widthScale, scale, 1f),
                ink, text, lettering)
        }

        for (side in listOf(-1, 1)) {
            block("shoe-$side", Material.CUT_COPPER, side * 1.1f, 0f, 0f, .20f, .18f, .34f)
            block("post-$side", Material.STRIPPED_SPRUCE_WOOD, side * 1.1f, .18f, 0f, .18f, 1.92f, .24f)
        }
        block("panel", Material.DARK_OAK_PLANKS, 0f, .66f, 0f, 2.02f, 1.44f, .15f)
        block("ledge", Material.SPRUCE_PLANKS, 0f, BASE.toFloat(), 0f, WIDTH.toFloat(), .12f, .36f)
        block("rim", Material.CUT_COPPER, 0f, 2.10f, 0f, 2.35f, .055f, .30f)
        block("cap", Material.OXIDIZED_CUT_COPPER, 0f, 2.155f, 0f, WIDTH.toFloat(), .105f, .40f)
        line("title", Component.text("Сдать ресурсы", TextColor.color(0xFFE09A)), 1.865f, .94f)
        val hint = Component.empty().append(contractLeftClick).append(Component.text(" или ")).append(contractRightClick)
            .append(Component.text(" Открыть", TextColor.color(0xFFF3DC)))
        line("hint", hint, .875f, .73f, widthScale = .60f)
        if (items.isEmpty()) line("empty", Component.text("Нет заказов", TextColor.color(0xE2D6C1)), 1.36f, .9f)
        // Fit a fifth buyer on the same board. Keep the four-card layout for smaller catalogs.
        val scale = 4f / maxOf(4, items.size)
        items.forEachIndexed { index, item ->
            val x = (index - (items.size - 1) / 2f) * .485f * scale
            block("paper-$index", Material.SMOOTH_SANDSTONE, x, 1.1f, .095f, .45f * scale, .54f, .04f)
            // As in the desks' request bubbles, undo ItemDisplay's Y half-turn and retain the GUI pose.
            parts += ScenePart.Item("sample-$index", pose(x, 1.37f, .14f, .41f * scale, .41f * scale, .02f, icon = true),
                ink, item, ItemDisplay.ItemDisplayTransform.GUI)
        }
        return SceneFrame(parts, audience)
    }
}
