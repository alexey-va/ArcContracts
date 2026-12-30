package ru.arc.contracts

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.ComponentIteratorType
import net.kyori.adventure.text.ObjectComponent
import net.kyori.adventure.text.`object`.PlayerHeadObjectContents
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status
import org.bukkit.plugin.java.JavaPlugin
import org.mockbukkit.mockbukkit.ServerMock
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.arc.config.ConfigManager
import ru.arc.core.PaperArcRuntime
import ru.arc.core.Tasks
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.player.PaperOfflinePlayerData
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture

class ContractWeeklyLeaderboardGuiTest {
    private class Viewer(server: ServerMock) : PlayerMock(server, "Viewer") {
        var pack = Status.SUCCESSFULLY_LOADED
        override fun getResourcePackStatus() = pack
    }

    private fun viewer() = Viewer(paper.server).also { paper.server.addPlayer(it) }

    private lateinit var paper: MockBukkitTestRuntime
    private lateinit var plugin: JavaPlugin
    private lateinit var root: Path
    private val plain = PlainTextComponentSerializer.plainText()

    @BeforeEach
    fun setUp() {
        ConfigManager.clear()
        paper = MockBukkitTestRuntime.open()
        plugin = paper.createSimplePlugin("ContractWeeklyLeaderboardGuiTest")
        PaperArcRuntime.installScheduling(plugin)
        root = Files.createTempDirectory("contract-weekly-top")
        Files.createDirectories(root.resolve("guis"))
        javaClass.classLoader.getResourceAsStream("guis/contracts.yml")!!.use {
            Files.copy(it, root.resolve("guis/contracts.yml"))
        }
        ContractWeeklyLeaderboardGui.start(ConfigManager.of(root, "guis/contracts.yml"), PaperOfflinePlayerData(root))
    }

    @AfterEach
    fun tearDown() {
        ContractWeeklyLeaderboardGui.shutdown()
        unmockkObject(ContractWeeklyLeaderboardGui, ContractsMenus, NpcContractDepositGui, ContractOriginGate, ContractsManager)
        Tasks.reset()
        paper.close()
        ConfigManager.clear()
        Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder<Path>()).forEach(Files::deleteIfExists) }
    }

    @Test
    fun `populated top shows eight rows names quantities and real paging with the original desk return`() {
        val player = viewer()
        val ids = (1..9).map { UUID(0, it.toLong()) }
        val entries = ids.mapIndexed { index, id -> ContractWeeklyLeaderboard.Entry(id.toString(), 10000L - index * 100) }
        val loaded = ContractWeeklyLeaderboardGui.Loaded(ContractWeeklyLeaderboard(
            ContractRotation.weekStart(System.currentTimeMillis()), entries, emptyMap()), 0,
            ids.mapIndexed { index, id -> id to "Supplier_${index + 1}" }.toMap())
        val screen = ContractWeeklyLeaderboardGui.screen(player, "food_orders", 2, 0, loaded, false)
        screen.id shouldBe "contracts.weekly-top"
        val text = screen.body.joinToString("\n") { plain.serialize(it.text) }
        text.contains("Supplier_1") shouldBe true
        text.contains("10000") shouldBe true
        text.contains("Supplier_8") shouldBe true
        text.contains("Supplier_9") shouldBe false
        val nodes = screen.body.last().text.iterable(ComponentIteratorType.DEPTH_FIRST).toList()
        nodes.any { it.font()?.asString() == "arc:dialog_panel_navy" } shouldBe true
        nodes.filterIsInstance<ObjectComponent>().map { (it.contents() as PlayerHeadObjectContents).id() } shouldBe ids.take(8)
        nodes.none { it.insertion() != null } shouldBe true
        screen.buttons.map { it.id.value } shouldBe listOf("weekly_top_desk", "weekly_top_refresh", "weekly_top_next")
        screen.buttons.last().closeDialogBeforeAction shouldBe false
        screen.buttons.first().closeDialogBeforeAction shouldBe true
        mockkObject(ContractOriginGate, NpcContractDepositGui)
        every { ContractOriginGate.canSubmit(player, "food_orders") } returns true
        every { NpcContractDepositGui.open(player, "food_orders", 2) } returns Unit
        screen.buttons.first().onClick.handle(mockk())
        verify(exactly = 1) { NpcContractDepositGui.open(player, "food_orders", 2) }

        val last = ContractWeeklyLeaderboardGui.screen(player, "food_orders", 2, 1, loaded.copy(page = 1), false)
        last.buttons.map { it.id.value } shouldBe listOf("weekly_top_desk", "weekly_top_refresh", "weekly_top_previous")
        last.body.joinToString { plain.serialize(it.text) }.contains("Supplier_9") shouldBe true
        exportContractDialog("weekly-top", screen)
        exportContractDialog("weekly-top-last", last)
        player.pack = Status.DECLINED
        val plainScreen = ContractWeeklyLeaderboardGui.screen(player, "food_orders", 2, 0, loaded, false)
        val plainNodes = plainScreen.body.last().text.iterable(ComponentIteratorType.DEPTH_FIRST).toList()
        plainNodes.none { it.font()?.namespace() == "arc" } shouldBe true
        plainNodes.filterIsInstance<ObjectComponent>().size shouldBe 8
        plain.serialize(plainScreen.body.last().text).contains("Supplier_8") shouldBe true
        exportContractDialog("weekly-top-unpacked", plainScreen)
    }

    @Test
    fun `empty failed and loading states remain readable and do not create unavailable page actions`() {
        val player = viewer()
        val empty = ContractWeeklyLeaderboardGui.Loaded(ContractWeeklyLeaderboard(
            ContractRotation.weekStart(System.currentTimeMillis()), emptyList(), emptyMap()), 0, emptyMap())
        val screen = ContractWeeklyLeaderboardGui.screen(player, "food_orders", 0, 0, empty, false)
        screen.body.any { plain.serialize(it.text).contains("нет подтверждённых") } shouldBe true
        screen.buttons.size shouldBe 2
        val incomplete = ContractWeeklyLeaderboardGui.screen(player, "food_orders", 0, 0,
            empty.copy(leaderboard = empty.leaderboard.copy(incompleteContracts = setOf("stone"))), false)
        incomplete.body.any { plain.serialize(it.text).contains("Часть сдач ещё проверяется") } shouldBe true
        val failed = ContractWeeklyLeaderboardGui.screen(player, "food_orders", 0, 0, null, true)
        failed.body.any { plain.serialize(it.text).contains("Не удалось") } shouldBe true
        failed.buttons.size shouldBe 2
        val loading = ContractWeeklyLeaderboardGui.screen(player, "food_orders", 0, 0, null, false)
        loading.buttons.map { it.id.value } shouldBe listOf("weekly_top_desk", "weekly_top_refresh")
    }

    @Test
    fun `warmup serves the first frame and every page from the same background read`() {
        val player = viewer()
        val future = CompletableFuture<ContractWeeklyLeaderboardGui.Loaded>()
        val screens = mutableListOf<PaperDialogScreen>()
        mockkObject(ContractWeeklyLeaderboardGui, ContractsMenus, ContractsManager)
        every { ContractWeeklyLeaderboardGui.load(any(), any()) } returns future
        every { ContractsManager.storesReady() } returns true
        ContractWeeklyLeaderboardGui.start(ConfigManager.of(root, "guis/contracts.yml"), PaperOfflinePlayerData(root))
        every { ContractsMenus.beginDialogFlow(player) } returns Unit
        every { ContractsMenus.openDialog(player, any(), any(), any()) } answers { screens += secondArg<PaperDialogScreen>() }
        paper.server.scheduler.performTicks(2)
        verify(exactly = 1) { ContractWeeklyLeaderboardGui.load(any(), any()) }
        val entries = (1..9).map { ContractWeeklyLeaderboard.Entry("name-$it", 100L - it) }
        future.complete(ContractWeeklyLeaderboardGui.Loaded(ContractWeeklyLeaderboard(
            ContractRotation.weekStart(System.currentTimeMillis()), entries, emptyMap()), 0, emptyMap()))
        paper.server.scheduler.performTicks(2)
        ContractWeeklyLeaderboardGui.open(player, "forge_orders", 0)
        screens.size shouldBe 1
        plain.serialize(screens.single().body.last().text).contains("name-1") shouldBe true
        screens.last().buttons.last().onClick.handle(mockk())
        plain.serialize(screens.last().body.last().text).contains("name-9") shouldBe true
        screens.last().buttons.single { it.id.value == "weekly_top_refresh" }.onClick.handle(mockk())
        screens.size shouldBe 3
        verify(exactly = 1) { ContractWeeklyLeaderboardGui.load(any(), any()) }
    }

    @Test
    fun `disabled contracts never schedule repository reads`() {
        mockkObject(ContractWeeklyLeaderboardGui, ContractsManager)
        every { ContractsManager.storesReady() } returns false
        ContractWeeklyLeaderboardGui.start(ConfigManager.of(root, "guis/contracts.yml"), PaperOfflinePlayerData(root))
        paper.server.scheduler.performTicks(25)
        verify(exactly = 0) { ContractWeeklyLeaderboardGui.load(any(), any()) }
    }

    @Test
    fun `one refresh per five minutes keeps last good result on failure and discards late weeks and lifecycles`() {
        ContractWeeklyLeaderboardGui.shutdown()
        val monday = ContractRotation.weekStart(System.currentTimeMillis())
        var time = monday
        val reads = mutableListOf<CompletableFuture<ContractWeeklyLeaderboardGui.Loaded>>()
        fun result() = ContractWeeklyLeaderboardGui.Loaded(
            ContractWeeklyLeaderboard(ContractRotation.weekStart(time), emptyList(), emptyMap()), 0, emptyMap())
        val cache = ContractWeeklyLeaderboardCache(
            load = { CompletableFuture<ContractWeeklyLeaderboardGui.Loaded>().also(reads::add) },
            now = { time },
        )
        cache.start()
        val scheduler = paper.server.scheduler
        scheduler.performTicks(2)
        reads.size shouldBe 1
        val first = result()
        reads.single().complete(first)
        scheduler.performTicks(2)
        cache.current().loaded shouldBe first
        repeat(30) { cache.current() }
        time += 299_999
        scheduler.performTicks(20)
        reads.size shouldBe 1
        time++
        scheduler.performTicks(20)
        reads.size shouldBe 2
        time += 300_000
        scheduler.performTicks(20)
        reads.size shouldBe 2
        reads.last().completeExceptionally(IllegalStateException("Refresh failed"))
        scheduler.performTicks(2)
        cache.current() shouldBe ContractWeeklyLeaderboardCache.Current(first, failed = true)
        scheduler.performTicks(20)
        reads.size shouldBe 3
        time = monday + ContractRotation.WEEK_MILLIS
        cache.current() shouldBe ContractWeeklyLeaderboardCache.Current()
        reads.last().complete(first)
        scheduler.performTicks(2)
        reads.size shouldBe 4
        cache.current().loaded shouldBe null
        reads.last().complete(result())
        scheduler.performTicks(2)
        cache.current() shouldBe ContractWeeklyLeaderboardCache.Current(result())
        time += 300_000
        scheduler.performTicks(20)
        reads.size shouldBe 5
        cache.close()
        reads.last().isCancelled shouldBe true
        reads.last().complete(result())
        scheduler.performTicks(25)
        cache.current().loaded shouldBe null
        reads.size shouldBe 5
    }
}

internal fun previewText(component: Component): String = LegacyComponentSerializer.builder()
    .character('§').hexColors().useUnusualXRepeatedCharacterHexFormat().build().serialize(component)

internal fun exportContractDialog(name: String, screen: PaperDialogScreen) = exportContractPreview(name, mapOf(
    "source" to screen.id,
    "title" to previewText(screen.title),
    "title-component" to GsonComponentSerializer.gson().serializeToTree(screen.title),
    "external-title-component" to GsonComponentSerializer.gson().serializeToTree(screen.externalTitle),
    "body" to screen.body.map {
        mapOf("text" to previewText(it.text), "width" to it.width, "component" to GsonComponentSerializer.gson().serializeToTree(it.text))
    },
    "buttons" to screen.buttons.map {
        mapOf("id" to it.id.value, "label" to previewText(it.label), "tooltip" to previewText(it.tooltip), "width" to it.width,
            "label-component" to GsonComponentSerializer.gson().serializeToTree(it.label),
            "tooltip-component" to GsonComponentSerializer.gson().serializeToTree(it.tooltip))
    },
    "columns" to screen.columns,
    "glyphs" to previewGlyphs(listOf(screen.title) + screen.body.map { it.text } + screen.buttons.map { it.label }),
))

private fun previewGlyphs(components: List<Component>): List<Map<String, String>> {
    val glyphs = linkedMapOf<String, String>()
    fun visit(component: Component, inheritedFont: String) {
        val font = component.font()?.asString() ?: inheritedFont
        if (component is TextComponent) component.content().codePoints().filter { Character.getType(it) == Character.PRIVATE_USE.toInt() }
            .forEach { glyphs[String(Character.toChars(it))] = font }
        component.children().forEach { visit(it, font) }
    }
    components.forEach { visit(it, "minecraft:default") }
    return glyphs.map { (character, provider) -> mapOf("character" to character, "provider" to provider) }
}

/** Optional source-derived evidence; the ordinary test suite has no renderer or pack dependency. */
internal fun exportContractPreview(name: String, values: Map<String, Any>) {
    val directory = System.getenv("CONTRACTS_PREVIEW_DIR")?.let(Path::of) ?: return
    Files.createDirectories(directory)
    Files.writeString(directory.resolve("$name.json"), com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(values))
}
