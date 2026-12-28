package ru.arc.contracts

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import net.citizensnpcs.api.CitizensAPI
import net.citizensnpcs.api.event.NPCRightClickEvent
import net.citizensnpcs.api.npc.MetadataStore
import net.citizensnpcs.api.npc.NPC
import net.citizensnpcs.api.npc.NPCRegistry
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.ComponentIteratorType
import net.kyori.adventure.text.TranslatableComponent
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.entity.Villager
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockbukkit.mockbukkit.ServerMock
import org.mockbukkit.mockbukkit.entity.PlayerMock
import ru.arc.config.ConfigManager
import ru.arc.contracts.api.ArcContractsHostConfiguration
import ru.arc.core.PaperArcRuntime
import ru.arc.core.Tasks
import ru.arc.paper.playerstate.NativePaperPlayerDataPersistence
import ru.arc.paper.player.PaperOfflinePlayerData
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.menu.DialogHeading
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogClickContext
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.redis.PaperRedisClient
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.concurrent.CompletableFuture

class NpcContractDepositGuiTest {
    private class BookReader(server: ServerMock) : PlayerMock(server, "Reader") {
        var pack: Status? = Status.DECLINED
        override fun getResourcePackStatus() = pack
    }

    private lateinit var paper: MockBukkitTestRuntime
    private lateinit var plugin: JavaPlugin
    private lateinit var dataRoot: Path

    private val server get() = paper.server

    @BeforeEach
    fun initializeContractMenus() {
        ConfigManager.clear()
        paper = MockBukkitTestRuntime.open()
        plugin = paper.createSimplePlugin("NpcContractDepositGuiTest")
        PaperArcRuntime.installScheduling(plugin)
        dataRoot = Files.createTempDirectory("arc-contracts-npc-menus")
        copyResource("guis/menus.yml", dataRoot.resolve("guis/menus.yml"))
        copyResource("guis/contracts.yml", dataRoot.resolve("guis/contracts.yml"))
        ContractsRuntime.install(plugin, TestHostConfiguration(dataRoot), null, null, ru.arc.config.ConfigManager.empty())
        ContractsMenus.initialize(plugin, dataRoot)
        mockkObject(ContractWeeklyLeaderboardGui)
        every { ContractWeeklyLeaderboardGui.load(any(), any()) } returns CompletableFuture.completedFuture(
            ContractWeeklyLeaderboardGui.Loaded(ContractWeeklyLeaderboard(
                ContractRotation.weekStart(System.currentTimeMillis()), emptyList(), emptyMap()), 0, emptyMap()),
        )
    }

    @AfterEach
    fun closeContractMenus() {
        NpcContractDepositGui.shutdown()
        unmockkObject(ContractWeeklyLeaderboardGui)
        ContractsMenus.close()
        ContractsRuntime.close()
        Tasks.reset()
        ConfigManager.clear()
        if (::paper.isInitialized) paper.close()
        if (::dataRoot.isInitialized) {
            Files.walk(dataRoot).use { paths ->
                paths.sorted(Comparator.reverseOrder<Path>()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    private fun copyResource(name: String, destination: Path) {
        val resource = requireNotNull(javaClass.classLoader.getResourceAsStream(name))
        Files.createDirectories(destination.parent)
        resource.use { input -> Files.newOutputStream(destination).use { output -> input.copyTo(output) } }
    }

    private class TestHostConfiguration(private val dataRoot: Path) : ArcContractsHostConfiguration {
        override fun ready(): java.util.concurrent.CompletableFuture<Void> = java.util.concurrent.CompletableFuture.completedFuture(null)
        override fun legacyDataPath(): Path = dataRoot
        override fun serverName(): String = "test-server"
        override fun sharedRedisAvailable(): Boolean = false
        override fun sharedRedisGeneration(): Long = 0L
        override fun commandText(key: String, fallback: String): Component = Component.text(fallback)
    }

    @Test
    fun `Mateo grants a nearby food desk only on a completed ordinary click`() {
        paper.createSimplePlugin("Citizens")
        val spawn = paper.addSimpleWorld(ContractOriginGate.ORIGIN_WORLD)
        val player = paper.addPlayer("Buyer")
        val anchor = spawn.spawnLocation
        val actor = mockk<Villager> {
            every { world } returns spawn
            every { location } returns anchor
        }
        val mateo = mockk<NPC> {
            every { id } returns 439
            every { isSpawned } returns true
            every { entity } returns actor
        }
        val registry = mockk<NPCRegistry> { every { getById(439) } returns mateo }
        val listener = ContractNpcAccessListener()
        mockkStatic(CitizensAPI::class)
        mockkObject(NpcContractDepositGui)
        try {
            every { CitizensAPI.getNPCRegistry() } returns registry
            every { NpcContractDepositGui.open(player, "food_orders", 0) } returns Unit
            fun click(cancel: Boolean = false) {
                val event = NPCRightClickEvent(mateo, player)
                listener.onNpcRightClick(event)
                event.isCancelled = cancel
                listener.revokeCancelledNpcClick(event)
            }
            player.teleport(anchor)
            ContractOriginGate.canSubmit(player, "food_orders") shouldBe false
            click()
            ContractOriginGate.canSubmit(player, "food_orders") shouldBe true
            ContractOriginGate.canSubmit(player, "forge_orders") shouldBe false
            player.isSneaking = true
            click()
            ContractOriginGate.canSubmit(player, "food_orders") shouldBe false
            player.isSneaking = false
            click(cancel = true)
            ContractOriginGate.canSubmit(player, "food_orders") shouldBe false
            player.teleport(anchor.clone().add(4.51, 0.0, 0.0))
            click()
            ContractOriginGate.canSubmit(player, "food_orders") shouldBe false
            verify(exactly = 1) { NpcContractDepositGui.open(player, "food_orders", 0) }
        } finally {
            ContractOriginGate.revoke(player.uniqueId)
            unmockkObject(NpcContractDepositGui)
            unmockkStatic(CitizensAPI::class)
        }
    }

    @Test
    fun `shared NPC menus leave the verified deposit grant for the contracts button`() {
        paper.createSimplePlugin("Citizens")
        val spawn = paper.addSimpleWorld(ContractOriginGate.ORIGIN_WORLD)
        val player = paper.addPlayer("Buyer").also { it.teleport(spawn.spawnLocation) }
        val actor = mockk<Villager> {
            every { world } returns spawn
            every { location } returns spawn.spawnLocation
        }
        val routes = mapOf(390 to "guild_orders", 439 to "food_orders", 350 to "forge_orders")
        val marker = "arc-origin-contract-desk-click"
        val npcs = routes.mapValues { (npcId, _) ->
            var markedEvent: Any? = null
            val metadata = mockk<MetadataStore> {
                every { set(marker, any()) } answers { markedEvent = secondArg<Any>() }
                every { get<Any>(marker) } answers { markedEvent }
            }
            mockk<NPC> {
                every { id } returns npcId
                every { isSpawned } returns true
                every { entity } returns actor
                every { data() } returns metadata
            }
        }
        val registry = mockk<NPCRegistry> { every { getById(any()) } answers { npcs[firstArg<Int>()] } }
        val listener = ContractNpcAccessListener()
        val commands = ContractsCommands(server.servicesManager)
        val opened = mutableListOf<String>()
        mockkStatic(CitizensAPI::class)
        mockkObject(NpcContractDepositGui)
        try {
            every { CitizensAPI.getNPCRegistry() } returns registry
            every { NpcContractDepositGui.open(player, any(), 0) } answers { opened += secondArg<String>() }
            fun click(npcId: Int, mark: Boolean = true, cancel: Boolean = false) {
                val npc = npcs.getValue(npcId)
                val event = NPCRightClickEvent(npc, player)
                listener.onNpcRightClick(event)
                if (mark) npc.data().set(marker, event)
                event.setDelayedCancellation(true)
                event.isCancelled = cancel
                listener.revokeCancelledNpcClick(event)
            }

            for (npcId in listOf(390, 439)) {
                val group = routes.getValue(npcId)
                opened.clear()
                click(npcId)
                ContractOriginGate.canSubmit(player, group) shouldBe true
                opened shouldBe emptyList()
                commands.execute(player, arrayOf("open", group))
                opened shouldBe listOf(group)

                click(npcId, cancel = true)
                ContractOriginGate.canSubmit(player, group) shouldBe false
                opened shouldBe listOf(group)

                // Citizens also sets delayed cancellation with a name tag in hand.
                click(npcId, mark = false)
                ContractOriginGate.canSubmit(player, group) shouldBe true
                opened shouldBe listOf(group, group)
            }
            opened.clear()
            click(350)
            opened shouldBe listOf("forge_orders")
        } finally {
            ContractOriginGate.revoke(player.uniqueId)
            unmockkObject(NpcContractDepositGui)
            unmockkStatic(CitizensAPI::class)
        }
    }

    @Test
    fun `catalog pages show whole book counts and navigate only to existing order ranges`() {
        val player = BookReader(server).also { server.addPlayer(it) }
        val plain = PlainTextComponentSerializer.plainText()
        val context = mockk<PaperDialogClickContext>()
        every { context.player } returns player
        val screens = mutableListOf<PaperDialogScreen>()
        fun button(id: String) = screens.last().buttons.single { it.id.value == "contracts_$id" }
        fun press(id: String) = button(id).onClick.handle(context)
        fun ids() = screens.last().buttons.map { it.id.value.removePrefix("contracts_") }
        val names = listOf(
            "Улов со спавна", "Свежие яблоки", "Красные грибы", "Пшеница для кухни", "Яйца для кухни", "Светящиеся ягоды",
            "Сырая курятина", "Сырой картофель", "Сырая крольчатина", "Сырая свинина", "Ломтики арбуза", "Иглобрюх",
            "Свежая морковь", "Сладкие ягоды", "Сырая баранина", "Любая сырая рыба", "Сырая треска", "Сырой лосось",
            "Свежая свёкла", "Тропическая рыба", "Сырая говядина", "Коричневые грибы", "Урожай с грядок",
        )
        var orders = names.mapIndexed { index, name ->
            foodOrder(10, "order_$index", if (index == 1) "minecraft:apple" else "minecraft:cod", name)
        }
        mockkObject(ContractsMenus, PaperOfflinePlayerData.Companion)
        mockkStatic(ContractsManager::class)
        try {
            every { PaperOfflinePlayerData.capture(server) } returns PaperOfflinePlayerData(dataRoot)
            every { ContractsMenus.beginDialogFlow(player) } returns Unit
            every { ContractsMenus.openDialog(player, any(), any(), any()) } answers { screens += secondArg<PaperDialogScreen>() }
            every { ContractsManager.currentPlayerViews(player.uniqueId, "food_orders", any(), any()) } answers { orders }
            every { ContractsManager.currentPlayerViews(player.uniqueId, null, any(), any()) } answers { orders }
            NpcContractsGui.start()
            player.gameMode = org.bukkit.GameMode.CREATIVE
            NpcContractsGui.openList(player, "food_orders")
            for (page in 1..4) {
                val screen = screens.last()
                exportContractDialog("catalog-$page", screen)
                val header = plain.serialize(screen.body.single().text)
                val facts = header.substringBefore("Страница")
                listOf("Заказов", "Собрано", "Можно сдать", "23").all { it in facts } shouldBe true
                facts.filter(Char::isDigit) shouldBe "2300"
                header.contains("Страница $page из 4") shouldBe true
                screen.buttons.filter { it.id.value.startsWith("contracts_order_") }.map { plain.serialize(it.label) } shouldBe
                    names.chunked(6)[page - 1].map { "$it · Матео · 1💰/шт. ›" }
                ids().filterNot { it.startsWith("order_") } shouldBe listOfNotNull(
                    "previous".takeIf { page > 1 }, "next".takeIf { page < 4 },
                )
                if (page == 1) plain.serialize(button("next").label) shouldBe "Следующая страница ›"
                if (page == 3) plain.serialize(button("next").tooltip).contains("Заказы 19–23 из 23") shouldBe true
                if (page < 4) press("next")
            }
            plain.serialize(button("previous").label) shouldBe "‹ Предыдущая страница"
            plain.serialize(button("previous").tooltip).contains("Страница 3 из 4") shouldBe true
            player.inventory.setItemInMainHand(ItemStack(Material.APPLE))
            press("previous")
            plain.serialize(screens.last().body.single().text).contains("Страница 3 из 4") shouldBe true
            plain.serialize(screens.last().body.single().text).substringBefore("Страница").filter(Char::isDigit) shouldBe "2310"
            exportContractDialog("catalog-stocked", screens.last())
            orders = orders.take(6)
            press("previous")
            plain.serialize(screens.last().body.single().text).contains("Страница") shouldBe false
            ids() shouldBe (0..5).map { "order_$it" }
            exportContractDialog("catalog-short", screens.last())
            orders = emptyList()
            NpcContractsGui.openList(player, "food_orders")
            ids() shouldBe listOf("refresh")
            plain.serialize(screens.last().body.single().text).contains("открытых заказов нет") shouldBe true
            exportContractDialog("catalog-empty", screens.last())
            orders = (1..13).map { foodOrder(10, "apples_$it", "minecraft:apple", "Яблоки $it") }
            NpcContractsGui.openList(player)
            ids().takeLast(2) shouldBe listOf("hand", "next")
            press("hand")
            ids().takeLast(2) shouldBe listOf("all", "next")
            press("next")
            ids().takeLast(3) shouldBe listOf("all", "previous", "next")
            plain.serialize(screens.last().body.single().text).contains("Страница 2 из 3") shouldBe true
            ContractOriginGate.canSubmit(player, "food_orders") shouldBe false
            verify(exactly = 0) { ContractsManager.submit(any(), any(), isNull(), isNull()) }
        } finally {
            NpcContractsGui.shutdown()
            unmockkStatic(ContractsManager::class)
            unmockkObject(ContractsMenus, PaperOfflinePlayerData.Companion)
        }
    }

    @Test
    fun `book keeps personal prices and remote access with or without the pack`() {
        val player = BookReader(server).also { server.addPlayer(it) }
        val plain = PlainTextComponentSerializer.plainText()
        val screens = mutableListOf<PaperDialogScreen>()
        val context = mockk<PaperDialogClickContext>()
        every { context.player } returns player
        val redis = mockk<PaperRedisClient>()
        every { redis.loadMapEntries(any(), player.uniqueId.toString()) } returns CompletableFuture.completedFuture(listOf(null))
        fun order(id: String, name: String, group: String, price: Long, cap: Long = 128): ResourceContractPlayerView {
            val view = foodOrder(cap, id, "minecraft:cod", name, 128)
            return view.copy(
                contract = view.contract.copy(group = group, windowEndsAt = ContractRotation.weekStart(System.currentTimeMillis()) + 604_800_000L),
                playerPayoutMinorPerUnit = price,
            )
        }
        val orders = listOf(
            order("iron", "Железная руда", "forge_orders", 750),
            order("book", "Книги с пером", "bank_orders", 1125),
            order("slate", "Колотый глубинный сланец", "guild_orders", 40),
            order("cod", "Сырая треска", "food_orders", 120),
            order("gold", "Золотые слитки", "bank_orders", 10000),
            order("wheat", "Пшеница для кухни", "food_orders", 160, 0),
            order("apples", "Свежие яблоки", "food_orders", 250),
        )
        fun button(id: String) = screens.last().buttons.single { it.id.value == "contracts_$id" }
        fun body() = screens.last().body.joinToString("\n") { plain.serialize(it.text) }
        fun checkIcons() = screens.last().buttons.forEach { button ->
            button.label.iterable(ComponentIteratorType.DEPTH_FIRST).count { it.font()?.asString() == "arc:dialog_button_icons" } shouldBe 1
        }
        mockkObject(ContractsMenus, PaperOfflinePlayerData.Companion)
        mockkStatic(ContractsManager::class)
        try {
            every { PaperOfflinePlayerData.capture(server) } returns PaperOfflinePlayerData(dataRoot)
            every { ContractsMenus.beginDialogFlow(player) } returns Unit
            every { ContractsMenus.openDialog(player, any(), any(), any()) } answers { screens += secondArg<PaperDialogScreen>() }
            every { ContractsManager.currentPlayerViews(player.uniqueId, null, any(), any()) } returns orders
            ContractsRuntime.replaceRedis(redis)
            NpcContractsGui.start()
            player.pack = Status.SUCCESSFULLY_LOADED
            NpcContractsGui.openSources(player)
            checkIcons()
            exportContractDialog("sources", screens.last())
            button("source_all").onClick.handle(context)
            screens.last().columns shouldBe 1
            checkIcons()
            plain.serialize(screens.last().externalTitle) shouldBe "Все заказы"
            screens.last().title.children().first() shouldBe DialogTextLayout.spacing.padding(30)
            screens.last().title.iterable(ComponentIteratorType.DEPTH_FIRST).single { it.font() == DialogHeading.H2.font }
                .hasDecoration(TextDecoration.BOLD) shouldBe false
            plain.serialize(button("order_1").label).contains("11,25💰/шт. ›") shouldBe true
            plain.serialize(button("order_2").label).contains("Колотый глубинный сланец") shouldBe true
            plain.serialize(button("order_5").label).contains("[Недоступно]") shouldBe true
            val tip = plain.serialize(button("order_1").tooltip)
            tip.lines().none { it.startsWith(" ") } shouldBe true
            tip.contains("\n\nВ инвентаре") shouldBe true
            exportContractDialog("book", screens.last())
            button("next").onClick.handle(context)
            checkIcons()
            exportContractDialog("book-last", screens.last())
            button("previous").onClick.handle(context)
            button("order_3").onClick.handle(context)
            screens.last().id shouldBe "contracts.detail"
            screens.last().buttons.map { it.id.value } shouldBe listOf("contracts_tracking")
            checkIcons()
            body().contains("Сдать продукты") shouldBe true
            body().contains("1,2💰") shouldBe true
            body().contains("ПКМ") shouldBe false
            exportContractDialog("detail", screens.last())
            NpcContractsGui.openDetail(player, "food_orders", "wheat")
            screens.last().buttons.isEmpty() shouldBe true
            body().contains("лимит по заказу исчерпан") shouldBe true
            exportContractDialog("detail-capped", screens.last())
            player.addAttachment(plugin, "arc.apply-rp", true)
            player.pack = null
            NpcContractsGui.openList(player)
            checkIcons()
            player.pack = Status.DECLINED
            NpcContractsGui.openList(player)
            screens.last().title shouldBe screens.last().externalTitle
            plain.serialize(button("order_1").label) shouldBe "Книги с пером · Артур · 11,25💰/шт. ›"
            exportContractDialog("book-plain", screens.last())
            button("order_1").onClick.handle(context)
            body().contains("11,25💰") shouldBe true
            body().codePoints().noneMatch { Character.getType(it) == Character.PRIVATE_USE.toInt() } shouldBe true
            exportContractDialog("detail-plain", screens.last())
            ContractOriginGate.canSubmit(player, "bank_orders") shouldBe false
            verify(exactly = 0) { ContractsManager.submit(any(), any(), isNull(), isNull()) }
        } finally {
            NpcContractsGui.shutdown()
            ContractsRuntime.replaceRedis(null)
            unmockkStatic(ContractsManager::class)
            unmockkObject(ContractsMenus, PaperOfflinePlayerData.Companion)
        }
    }

    @Test
    fun `hand search follows plain item rules and rechecks the order without opening a remote desk`() {
        val player = BookReader(server).also { server.addPlayer(it) }
        val plain = PlainTextComponentSerializer.plainText()
        val context = mockk<PaperDialogClickContext>()
        every { context.player } returns player
        val screens = mutableListOf<PaperDialogScreen>()
        fun press(id: String) = screens.last().buttons.single { it.id.value == "contracts_$id" }.onClick.handle(context)
        fun body() = screens.last().body.joinToString("\n") { plain.serialize(it.text) }
        val commands = ContractsCommands(server.servicesManager)
        val cod = foodOrder(10, "food_cod", "minecraft:cod", "Сырая треска")
        val fish = foodOrder(10, "food_fish", PaperContractItems.ANY_RAW_FISH, "Любая сырая рыба")
        val expired = cod.copy(contract = cod.contract.copy(id = "expired", windowEndsAt = 1_001L))
        val custom = foodOrder(10, "food_custom_catch", PaperContractItems.CUSTOM_CATCH, "Улов со спавна")
        var orders = listOf(cod, fish, expired, foodOrder(10), custom)
        mockkObject(ContractsMenus, PaperOfflinePlayerData.Companion)
        mockkStatic(ContractsManager::class)
        try {
            every { PaperOfflinePlayerData.capture(server) } returns PaperOfflinePlayerData(dataRoot)
            every { ContractsMenus.beginDialogFlow(player) } returns Unit
            every { ContractsMenus.openDialog(player, any(), any(), any()) } answers { screens += secondArg<PaperDialogScreen>() }
            every { ContractsManager.currentPlayerViews(player.uniqueId, null, any(), any()) } answers { orders }
            NpcContractsGui.start()
            commands.execute(player, arrayOf("hand"))
            screens.last().id shouldBe "contracts.hand"
            body().contains("основную руку") shouldBe true
            exportContractDialog("hand-empty", screens.last())
            press("all")
            screens.last().id shouldBe "contracts.catalog"
            val catchOrder = screens.last().buttons.single { plain.serialize(it.label).contains("Улов со спавна") }
            plain.serialize(catchOrder.tooltip).contains("0 шт.") shouldBe true
            ContractBookAvailability.resolve(custom, 0, false) shouldBe ContractBookAvailability.ITEMS_MISSING
            ContractBookAvailability.resolve(custom, 10, false) shouldBe ContractBookAvailability.ORIGIN_REQUIRED
            ContractBookAvailability.resolve(custom, 10, true) shouldBe ContractBookAvailability.READY
            catchOrder.onClick.handle(context)
            screens.last().id shouldBe "contracts.detail"
            body().contains("Матео в баре на спавне") shouldBe true
            body().contains("0 шт.") shouldBe true
            screens.last().numberInputs.isEmpty() shouldBe true
            player.inventory.setItemInMainHand(ItemStack(Material.COD).apply {
                editMeta {
                    it.itemName(Component.text("Тунец"))
                    // MockBukkit ignores item_name in isSimilar. Keep non-vanilla item data as on a real catch.
                    it.persistentDataContainer.set(NamespacedKey("fixture", "id"), PersistentDataType.STRING, "tuna_fish")
                }
            })
            commands.execute(player, arrayOf("hand"))
            body().contains("Этот предмет не подходит") shouldBe true
            screens.last().buttons.map { it.id.value } shouldBe listOf("contracts_refresh", "contracts_all")
            press("all")
            player.inventory.setItemInMainHand(ItemStack(Material.COD, 3))
            press("hand")
            screens.last().buttons.map { plain.serialize(it.label) } shouldBe
                listOf("Сырая треска · Матео · 1💰/шт. ›", "Любая сырая рыба · Матео · 1💰/шт. ›", "Все заказы ›")
            player.pack = Status.SUCCESSFULLY_LOADED
            NpcContractsGui.openHand(player)
            exportContractDialog("hand-fish", screens.last())
            screens.last().body.single().text.containsTranslation(Material.COD.translationKey()) shouldBe true
            plain.serialize(screens.last().buttons.first().tooltip).contains("Матео") shouldBe true
            press("order_0")
            screens.last().id shouldBe "contracts.detail"
            body().contains("Матео в баре на спавне") shouldBe true
            body().contains("Сдать продукты") shouldBe true
            exportContractDialog("hand-detail", screens.last())
            player.pack = Status.DECLINED
            player.inventory.itemInMainHand shouldBe ItemStack(Material.COD, 3)
            commands.execute(player, arrayOf("hand"))
            orders = listOf(cod.copy(contract = cod.contract.copy(windowStartsAt = 2_000)))
            press("order_0")
            screens.last().id shouldBe "contracts.hand"
            player.inventory.setItemInMainHand(ItemStack(Material.COOKED_COD))
            press("order_0")
            body().contains("нет заказов") shouldBe true
            player.inventory.setItemInMainHand(ItemStack(Material.COD).apply {
                editMeta { it.displayName(Component.text("Особая треска")) }
            })
            press("refresh")
            body().contains("без переименования") shouldBe true
            screens.last().buttons.map { it.id.value } shouldBe listOf("contracts_refresh", "contracts_all")
            withHarvest(paper) {
                orders = listOf(
                    foodOrder(10, "food_custom_harvest", PaperContractItems.CUSTOM_HARVEST, "Урожай с грядок"),
                    foodOrder(10, "food_apple", "minecraft:apple", "Свежие яблоки"),
                )
                player.inventory.setItemInMainHand(crop("customcrops:tomato_silver_star", 2))
                press("refresh")
                body().contains("Помидор") shouldBe true
                screens.last().buttons.map { plain.serialize(it.label) } shouldBe
                    listOf("Урожай с грядок · Матео · 1💰/шт. ›", "Все заказы ›")
                player.inventory.setItemInMainHand(ItemStack(Material.APPLE))
                press("order_0")
                screens.last().buttons.map { plain.serialize(it.label) } shouldBe
                    listOf("Свежие яблоки · Матео · 1💰/шт. ›", "Все заказы ›")
            }
            ContractOriginGate.canSubmit(player, "food_orders") shouldBe false
            verify(exactly = 0) { ContractsManager.submit(any(), any(), isNull(), isNull()) }
        } finally {
            NpcContractsGui.shutdown()
            unmockkStatic(ContractsManager::class)
            unmockkObject(ContractsMenus, PaperOfflinePlayerData.Companion)
        }
    }

    @Test
    fun `an uncertain sale gives the original copyable reference and never repeats on a second click`() {
        val plain = PlainTextComponentSerializer.plainText()
        val id = "arc-ef9a42e1-9cfa-4c93-81d8-04ff5b52365a"
        mockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
        mockkStatic(ContractsManager::class)
        try {
            NpcContractDepositGui.start(offlinePlayers = PaperOfflinePlayerData(dataRoot))
            for (outcome in listOf(ContractSubmissionOutcome.ManualReview(id), ContractSubmissionOutcome.Unavailable(id))) {
                val player = server.addPlayer()
                every { ContractOriginGate.canSubmit(player, "food_orders") } returns true
                every { NativePaperPlayerDataPersistence.persist(player) } returns Unit
                every { ContractsManager.currentPlayerViews(player.uniqueId, "food_orders", any(), any()) } returns listOf(foodOrder(10))
                every { ContractsManager.quote(player, any(), any()) } answers {
                    ContractSubmissionQuote(secondArg(), 1000, player.uniqueId.toString(), thirdArg(), 300L, 0, 1500)
                }
                every { ContractsManager.submit(player, any(), null, any()) } returns CompletableFuture.completedFuture(outcome)
                NpcContractDepositGui.open(player, "food_orders")
                plain.serialize(requireNotNull(player.nextComponentMessage())).contains("выйти на смену") shouldBe true
                val view = player.openInventory
                view.setCursor(ItemStack(Material.BROWN_MUSHROOM, 3))
                server.pluginManager.callEvent(InventoryClickEvent(view, InventoryType.SlotType.CONTAINER,
                    5, ClickType.LEFT, InventoryAction.PLACE_ALL))
                repeat(2) {
                    server.pluginManager.callEvent(InventoryClickEvent(view, InventoryType.SlotType.CONTAINER,
                        4, ClickType.LEFT, InventoryAction.PICKUP_ALL))
                    server.scheduler.performTicks(5)
                }
                val receipt = requireNotNull(player.nextComponentMessage())
                plain.serialize(receipt).contains(id) shouldBe true
                plain.serialize(receipt).contains("Не повторяйте") shouldBe true
                receipt.clickEvent() shouldBe ClickEvent.copyToClipboard(id)
                verify(exactly = 1) { ContractsManager.submit(player, any(), null, any()) }
                view.topInventory.getItem(4)!!.plainDisplayName() shouldBe "Сдача на проверке"
                player.closeInventory()
            }
        } finally {
            NpcContractDepositGui.shutdown()
            unmockkStatic(ContractsManager::class)
            unmockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
        }
    }

    @Test
    fun `completed selected orders stay as barriers with their own weekly leaders and cannot be submitted`() {
        val player = server.addPlayer("Visitor")
        val orderLeader = server.addPlayer("StoneLeader")
        val globalLeader = server.addPlayer("GlobalLeader")
        val base = foodOrder(playerRemaining = 0)
        val completed = base.copy(contract = base.contract.copy(status = ContractStatus.COMPLETED.label,
            acceptedQuantity = 1536, remainingQuantity = 0), playerAcceptedQuantity = 10)
        every { ContractWeeklyLeaderboardGui.load(any(), any()) } returns CompletableFuture.completedFuture(
            ContractWeeklyLeaderboardGui.Loaded(ContractWeeklyLeaderboard(
                ContractRotation.weekStart(System.currentTimeMillis()),
                listOf(ContractWeeklyLeaderboard.Entry(globalLeader.uniqueId.toString(), 9000)),
                mapOf(completed.contract.id to listOf(ContractWeeklyLeaderboard.Entry(orderLeader.uniqueId.toString(), 1500))),
            ), 0, emptyMap()),
        )
        mockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
        mockkStatic(ContractsManager::class)
        var submissionCalls = 0
        try {
            every { ContractOriginGate.canSubmit(player, "food_orders") } returns true
            every { NativePaperPlayerDataPersistence.persist(player) } returns Unit
            every { ContractsManager.currentPlayerViews(player.uniqueId, "food_orders", any(), any()) } returns listOf(completed)
            every { ContractsManager.quote(player, any(), any()) } returns null
            every { ContractsManager.submit(player, any(), null, any()) } answers {
                submissionCalls++
                CompletableFuture.completedFuture(ContractSubmissionOutcome.Unavailable("unexpected"))
            }
            NpcContractDepositGui.start(offlinePlayers = PaperOfflinePlayerData(dataRoot))
            NpcContractDepositGui.open(player, "food_orders")
            server.scheduler.performTicks(2)
            val view = player.openInventory
            val item = view.topInventory.getItem(0)!!
            item.type shouldBe Material.BARRIER
            item.plainDisplayName() shouldBe "Коричневые грибы"
            val lore = item.plainLore().joinToString("\n")
            lore.contains("Сейчас недоступен") shouldBe true
            lore.contains("1536 / 1536") shouldBe true
            lore.contains("Вы сдали: 10") shouldBe true
            lore.contains("StoneLeader — 1500") shouldBe true
            lore.contains("GlobalLeader") shouldBe false
            view.topInventory.getItem(49)!!.plainDisplayName() shouldBe "Топ поставщиков недели"
            view.setCursor(ItemStack(Material.BROWN_MUSHROOM, 8))
            server.pluginManager.callEvent(InventoryClickEvent(view, InventoryType.SlotType.CONTAINER,
                5, ClickType.LEFT, InventoryAction.PLACE_ALL))
            server.pluginManager.callEvent(InventoryClickEvent(view, InventoryType.SlotType.CONTAINER,
                4, ClickType.LEFT, InventoryAction.PICKUP_ALL))
            server.scheduler.performTicks(2)
            submissionCalls shouldBe 0
            view.topInventory.getItem(5) shouldBe ItemStack(Material.BROWN_MUSHROOM, 8)
            exportContractPreview("completed-order", mapOf(
                "name" to previewText(item.itemMeta.displayName()!!),
                "lore" to item.itemMeta.lore()!!.map(::previewText), "material" to item.type.name,
            ))
            every { ContractWeeklyLeaderboardGui.load(any(), any()) } returns CompletableFuture.failedFuture(IllegalStateException("fixture refresh failure"))
            server.scheduler.performTicks(101)
            val unavailableLore = view.topInventory.getItem(0)!!.plainLore().joinToString("\n")
            unavailableLore.contains("Топ временно недоступен") shouldBe true
            unavailableLore.contains("StoneLeader") shouldBe false
            every { ContractWeeklyLeaderboardGui.load(any(), any()) } returns CompletableFuture.completedFuture(
                ContractWeeklyLeaderboardGui.Loaded(ContractWeeklyLeaderboard(
                    ContractRotation.weekStart(System.currentTimeMillis()), emptyList(), emptyMap()), 0, emptyMap()),
            )
            var leaderboard: PaperDialogScreen? = null
            mockkObject(ContractsMenus)
            every { ContractsMenus.openDialog(player, any(), any(), any()) } answers {
                leaderboard = secondArg()
            }
            server.pluginManager.callEvent(InventoryClickEvent(view, InventoryType.SlotType.CONTAINER,
                49, ClickType.LEFT, InventoryAction.PICKUP_ALL))
            server.scheduler.performTicks(2)
            ContractDeskStorage(player, "food_orders", { false }).snapshot().all { it == null } shouldBe true
            player.inventory.contents.filterNotNull().filter { it.type == Material.BROWN_MUSHROOM }.sumOf { it.amount } shouldBe 8
            leaderboard!!.buttons.first().onClick.handle(mockk())
            player.openInventory.topInventory.size shouldBe 54
            player.openInventory.topInventory.getItem(0)!!.type shouldBe Material.BARRIER
            unmockkObject(ContractsMenus)
        } finally {
            NpcContractDepositGui.shutdown()
            unmockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
            unmockkStatic(ContractsManager::class)
            unmockkObject(ContractsMenus)
        }
    }

    @Test
    @Suppress("DEPRECATION") // Verify the existing integer custom-model-data contract used by the resource pack.
    fun `all NPC groups stage input then sell only offered items and keep the same chest open`() {
        val player = server.addPlayer()
        mockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
        every { NativePaperPlayerDataPersistence.persist(player) } returns Unit // The platform port is verified separately.
        mockkStatic(ContractsManager::class)
        try {
            server.scheduler.cancelTasks(plugin) // Isolate the desk from unrelated boot-time NPC tasks.
            NpcContractDepositGui.start(offlinePlayers = PaperOfflinePlayerData(dataRoot))
            for (group in listOf("food_orders", "forge_orders", "bank_orders", "guild_orders")) {
                val definition = ResourceContractDefinition("order_$group", "Треска", "minecraft:cod",
                    ContractFunding.SERVER_ENVELOPE, 1000, Long.MAX_VALUE, 100, 500_000, 1536, 1536,
                    maxSubmissionQuantity = 1536, group = group)
                val view = ResourceContractPlayerView(ResourceContractView(definition.id, definition.displayName,
                    definition.itemKey, "server-envelope", "open", definition.windowStartsAt, definition.windowEndsAt,
                    100, 500_000, 0, 0, 1536, 0, 0, 1536, 0, group), 1, 1536, 1536, 0, 0, 1536, 100,
                    10_000, 10_000, definition, 0, 1500)
                every { ContractOriginGate.canSubmit(player, group) } returns true
                every { ContractsManager.currentPlayerViews(player.uniqueId, group, any(), any()) } returns if (group == "food_orders") (1..23).map { index ->
                    view.copy(contract = view.contract.copy(id = "order_${group}_$index", displayName = "Треска $index"))
                } else listOf(view)
                every { ContractsManager.quote(player, any(), any()) } answers {
                    ContractSubmissionQuote(secondArg(), 1000, player.uniqueId.toString(), thirdArg(),
                        thirdArg<Int>() * 100L, 0, 1500)
                }
                var saleCalls = 0
                every { ContractsManager.submit(player, any(), null, any()) } answers {
                    saleCalls++
                    val quote = secondArg<ContractSubmissionQuote>()
                    val prepared = arg<PreparedContractInventory>(3)
                    runBlocking { prepared.removeExact() } shouldBe ContractInventoryMutation.Confirmed
                    CompletableFuture.completedFuture(ContractSubmissionOutcome.Committed(
                        ContractSubmissionReceipt("test-$saleCalls", player.uniqueId.toString(), quote.quantity.toLong(), quote.payoutMinor, 1600)))
                }
                player.inventory.clear()
                player.inventory.setItem(0, ItemStack(Material.COD, 64)) // Unoffered stock must remain.
                NpcContractDepositGui.open(player, group)
                server.scheduler.performTicks(1) // Complete the independent, read-only leaderboard refresh.
                val inventoryView = player.openInventory
                val top = inventoryView.topInventory
                top.size shouldBe 54
                PlainTextComponentSerializer.plainText().serialize(inventoryView.title()) shouldBe when (group) {
                    "food_orders" -> "Матео · продукты для бара"
                    "forge_orders" -> "Заказы кузницы"
                    "bank_orders" -> "Закупки палаты сделок"
                    else -> "Снабжение гильдии"
                }
                val layout = ContractsMenus.current().catalog.require(ContractsMenuSchema.CONTRACT_DESKS.getValue(6))
                val deposits = layout.region(ContractsMenuSchema.CONTRACT_DEPOSIT).map { it.index }
                deposits shouldBe (0 until 6).flatMap { row -> (5..8).map { row * 9 + it } }
                deposits.forEachIndexed { index, slot ->
                    val offered = ItemStack(Material.COD, index + 1)
                    inventoryView.setCursor(offered)
                    server.pluginManager.callEvent(InventoryClickEvent(inventoryView, InventoryType.SlotType.CONTAINER,
                        slot, ClickType.LEFT, InventoryAction.PLACE_ALL))
                    top.getItem(slot) shouldBe offered
                    inventoryView.cursor.type.isAir shouldBe true
                }
                ContractDeskStorage(player, group, { false }).snapshot().map { it?.amount } shouldBe (1..24).toList()
                saleCalls shouldBe 0
                fun assertArrows() {
                    top.getItem(45)!!.itemMeta.customModelData shouldBe 11009
                    top.getItem(48)!!.itemMeta.customModelData shouldBe 11008
                }
                fun clickPage(slot: Int) {
                    server.pluginManager.callEvent(InventoryClickEvent(inventoryView,
                        InventoryType.SlotType.CONTAINER, slot, ClickType.LEFT, InventoryAction.PICKUP_ALL))
                    server.scheduler.performTicks(2) // Core dispatches the click, then the top completes on its own tick.
                }
                assertArrows()
                val firstOrder = top.getItem(0)!!.clone()
                clickPage(45)
                top.getItem(0) shouldBe firstOrder
                assertArrows()
                if (group == "food_orders") {
                    for ((slot, index) in listOf(46 to 21, 47 to 22)) {
                        top.getItem(slot)!!.type shouldBe Material.COD
                        PlainTextComponentSerializer.plainText().serialize(top.getItem(slot)!!.itemMeta.displayName()!!)
                            .contains("Треска $index") shouldBe true
                    }
                    clickPage(48)
                    PlainTextComponentSerializer.plainText().serialize(top.getItem(0)!!.itemMeta.displayName()!!)
                        .contains("Треска 23") shouldBe true
                    top.getItem(19)!!.type shouldBe Material.LIGHT_GRAY_STAINED_GLASS_PANE
                    assertArrows()
                    ContractDeskStorage(player, group, { false }).snapshot().map { it?.amount } shouldBe (1..24).toList()
                    saleCalls shouldBe 0
                }
                val lastPageOrder = top.getItem(0)!!.clone()
                clickPage(48)
                top.getItem(0) shouldBe lastPageOrder
                assertArrows()
                ContractDeskStorage(player, group, { false }).snapshot().map { it?.amount } shouldBe (1..24).toList()
                saleCalls shouldBe 0
                top.getItem(46)!!.type shouldBe Material.LIGHT_GRAY_STAINED_GLASS_PANE
                top.getItem(46)!!.itemMeta.hasCustomModelData() shouldBe false
                fun sell() = server.pluginManager.callEvent(InventoryClickEvent(inventoryView,
                    InventoryType.SlotType.CONTAINER, layout.slot("sell").index, ClickType.LEFT, InventoryAction.PICKUP_ALL))
                sell()
                server.scheduler.performTicks(5)
                saleCalls shouldBe 1
                deposits.forEach { slot -> top.getItem(slot) shouldBe null }
                player.inventory.getItem(0) shouldBe ItemStack(Material.COD, 64)
                (player.openInventory.topInventory === top) shouldBe true
                val soldButton = top.getItem(layout.slot("sell").index)!!
                soldButton.assertDeskTooltip()
                val soldTitle = soldButton.plainDisplayName()
                soldTitle.contains("Сдано") shouldBe true
                soldTitle.contains("+300") shouldBe true
                soldButton.itemMeta.lore().orEmpty().any { line ->
                    line.containsTranslation(Material.COD.translationKey()) &&
                        PlainTextComponentSerializer.plainText().serialize(line).contains("300")
                } shouldBe true
                val completedName = soldButton.itemMeta.displayName()
                val completedLore = soldButton.itemMeta.lore()
                server.scheduler.performTicks(100)
                top.getItem(layout.slot("sell").index)!!.itemMeta.displayName() shouldBe completedName
                top.getItem(layout.slot("sell").index)!!.itemMeta.lore() shouldBe completedLore
                sell()
                server.scheduler.performTicks(5)
                saleCalls shouldBe 1
                player.closeInventory()
            }
        } finally {
            NpcContractDepositGui.shutdown()
            unmockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
            unmockkStatic(ContractsManager::class)
            ContractsMenus.close()
        }
    }

    @Test
    fun `staged mushrooms show the exhausted player limit without submitting`() {
        val player = server.addPlayer()
        var submitCalls = 0
        mockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
        every { NativePaperPlayerDataPersistence.persist(player) } returns Unit
        mockkStatic(ContractsManager::class)
        try {
            server.scheduler.cancelTasks(plugin)
            NpcContractDepositGui.start(offlinePlayers = PaperOfflinePlayerData(dataRoot))
            every { ContractOriginGate.canSubmit(player, "food_orders") } returns true
            every { ContractsManager.currentPlayerViews(player.uniqueId, "food_orders", any(), any()) } answers {
                listOf(foodOrder(playerRemaining = 0))
            }
            every { ContractsManager.quote(player, any(), any()) } returns null
            every { ContractsManager.submit(player, any(), null, any()) } answers {
                submitCalls++
                CompletableFuture.completedFuture(ContractSubmissionOutcome.Unavailable("unexpected"))
            }
            player.inventory.setItem(0, ItemStack(Material.BROWN_MUSHROOM, 64))
            NpcContractDepositGui.open(player, "food_orders")
            val inventoryView = player.openInventory
            val top = inventoryView.topInventory
            val layout = ContractsMenus.current().catalog.require(ContractsMenuSchema.CONTRACT_DESKS.getValue(6))
            val depositSlot = layout.region(ContractsMenuSchema.CONTRACT_DEPOSIT).first().index

            inventoryView.setCursor(ItemStack(Material.BROWN_MUSHROOM, 16))
            server.pluginManager.callEvent(InventoryClickEvent(inventoryView, InventoryType.SlotType.CONTAINER,
                depositSlot, ClickType.LEFT, InventoryAction.PLACE_ALL))
            server.scheduler.performTicks(1)
            top.getItem(depositSlot) shouldBe ItemStack(Material.BROWN_MUSHROOM, 16)

            val button = top.getItem(layout.slot("sell").index)!!
            button.assertDeskTooltip()
            button.plainDisplayName().contains("Лимит исчерпан") shouldBe true
            button.itemMeta.lore().orEmpty().any { line -> line.containsTranslation(Material.BROWN_MUSHROOM.translationKey()) } shouldBe true
            button.plainLore().any { it.contains("16") } shouldBe true
            button.plainLore().any { it.contains("Ваш лимит по заказу исчерпан") } shouldBe true

            server.pluginManager.callEvent(InventoryClickEvent(inventoryView, InventoryType.SlotType.CONTAINER,
                layout.slot("sell").index, ClickType.LEFT, InventoryAction.PICKUP_ALL))
            server.scheduler.performTicks(5)
            submitCalls shouldBe 0
            ContractDeskStorage(player, "food_orders", { false }).snapshot()[0] shouldBe ItemStack(Material.BROWN_MUSHROOM, 16)
            player.inventory.getItem(0) shouldBe ItemStack(Material.BROWN_MUSHROOM, 64)
            top.getItem(layout.slot("sell").index)!!.plainDisplayName().contains("Лимит исчерпан") shouldBe true
        } finally {
            NpcContractDepositGui.shutdown()
            unmockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
            unmockkStatic(ContractsManager::class)
            ContractsMenus.close()
        }
    }

    @Test
    fun `cursor and native save failures preserve staged goods and allow one successful retry`() {
        val player = server.addPlayer()
        val staged = ItemStack(Material.BROWN_MUSHROOM, 8)
        val untouchedStock = ItemStack(Material.DIAMOND, 3)
        var failPersistence = false
        var submitCalls = 0
        mockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
        every { NativePaperPlayerDataPersistence.persist(player) } answers {
            if (failPersistence) throw IllegalStateException("injected player-data save failure")
            Unit
        }
        mockkStatic(ContractsManager::class)
        try {
            server.scheduler.cancelTasks(plugin)
            NpcContractDepositGui.start(offlinePlayers = PaperOfflinePlayerData(dataRoot))
            every { ContractOriginGate.canSubmit(player, "food_orders") } returns true
            every { ContractsManager.currentPlayerViews(player.uniqueId, "food_orders", any(), any()) } returns
                listOf(foodOrder(playerRemaining = 10))
            every { ContractsManager.quote(player, any(), any()) } answers {
                val quantity = thirdArg<Int>()
                ContractSubmissionQuote(secondArg(), 1_000, player.uniqueId.toString(), quantity,
                    quantity * 100L, 0, 1_500)
            }
            every { ContractsManager.submit(player, any(), null, any()) } answers {
                submitCalls++
                val quote = secondArg<ContractSubmissionQuote>()
                val prepared = arg<PreparedContractInventory>(3)
                runBlocking { prepared.removeExact() } shouldBe ContractInventoryMutation.Confirmed
                CompletableFuture.completedFuture(ContractSubmissionOutcome.Committed(
                    ContractSubmissionReceipt("retry-sale", player.uniqueId.toString(), quote.quantity.toLong(),
                        quote.payoutMinor, 1_600),
                ))
            }

            player.inventory.clear()
            player.inventory.setItem(0, untouchedStock.clone())
            NpcContractDepositGui.open(player, "food_orders")
            val inventoryView = player.openInventory
            val top = inventoryView.topInventory
            val layout = ContractsMenus.current().catalog.require(ContractsMenuSchema.CONTRACT_DESKS.getValue(6))
            val depositSlot = layout.region(ContractsMenuSchema.CONTRACT_DEPOSIT).first().index
            val sellSlot = layout.slot("sell").index

            inventoryView.setCursor(staged.clone())
            server.pluginManager.callEvent(InventoryClickEvent(inventoryView, InventoryType.SlotType.CONTAINER,
                depositSlot, ClickType.LEFT, InventoryAction.PLACE_ALL))
            server.scheduler.performTicks(1)
            top.getItem(depositSlot) shouldBe staged
            inventoryView.cursor.type.isAir shouldBe true

            fun assertStagedAndUntouched() {
                val snapshot = ContractDeskStorage(player, "food_orders", { false }).snapshot()
                snapshot[0] shouldBe staged
                snapshot.drop(1).all { it == null } shouldBe true
                top.getItem(depositSlot) shouldBe staged
                player.inventory.getItem(0) shouldBe untouchedStock
            }

            fun clickSell() {
                server.pluginManager.callEvent(InventoryClickEvent(inventoryView, InventoryType.SlotType.CONTAINER,
                    sellSlot, ClickType.LEFT, InventoryAction.PICKUP_ALL))
                server.scheduler.performTicks(5)
            }

            inventoryView.setCursor(ItemStack(Material.STICK, 1))
            clickSell()
            submitCalls shouldBe 0
            inventoryView.cursor shouldBe ItemStack(Material.STICK, 1)
            PlainTextComponentSerializer.plainText().serialize(requireNotNull(player.nextActionBar()))
                .contains("курсора") shouldBe true
            assertStagedAndUntouched()
            top.getItem(sellSlot)!!.plainDisplayName().contains("Принимаем товары") shouldBe false

            inventoryView.setCursor(null)
            failPersistence = true
            clickSell()
            submitCalls shouldBe 0
            assertStagedAndUntouched()
            PlainTextComponentSerializer.plainText().serialize(requireNotNull(player.nextActionBar()))
                .contains("сохранить инвентарь") shouldBe true
            top.getItem(sellSlot)!!.plainDisplayName().contains("Не удалось сдать") shouldBe true

            failPersistence = false
            clickSell()
            submitCalls shouldBe 1
            ContractDeskStorage(player, "food_orders", { false }).snapshot().all { it == null } shouldBe true
            top.getItem(depositSlot) shouldBe null
            player.inventory.getItem(0) shouldBe untouchedStock
            (player.openInventory.topInventory === top) shouldBe true

            clickSell()
            submitCalls shouldBe 1
        } finally {
            NpcContractDepositGui.shutdown()
            unmockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
            unmockkStatic(ContractsManager::class)
            ContractsMenus.close()
        }
    }

    @Test
    fun `mixed ready and capped goods have grouped sell lore and one final action`() {
        val player = server.addPlayer()
        val orders = listOf(
            foodOrder(playerRemaining = 64, id = "berries-order", itemKey = "minecraft:glow_berries",
                displayName = "Светящиеся ягоды", playerCap = 64),
            foodOrder(playerRemaining = 0),
        )
        var submitCalls = 0
        mockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
        every { NativePaperPlayerDataPersistence.persist(player) } returns Unit
        mockkStatic(ContractsManager::class)
        try {
            server.scheduler.cancelTasks(plugin)
            NpcContractDepositGui.start(offlinePlayers = PaperOfflinePlayerData(dataRoot))
            every { ContractOriginGate.canSubmit(player, "food_orders") } returns true
            every { ContractsManager.currentPlayerViews(player.uniqueId, "food_orders", any(), any()) } returns orders
            every { ContractsManager.quote(player, any(), any()) } answers {
                val quantity = thirdArg<Int>()
                ContractSubmissionQuote(secondArg(), 1_000, player.uniqueId.toString(), quantity,
                    quantity * 100L, 0, 1_500)
            }
            every { ContractsManager.submit(player, any(), null, any()) } answers {
                submitCalls++
                CompletableFuture.completedFuture(ContractSubmissionOutcome.Unavailable("unexpected"))
            }
            NpcContractDepositGui.open(player, "food_orders")
            val inventoryView = player.openInventory
            val top = inventoryView.topInventory
            val layout = ContractsMenus.current().catalog.require(ContractsMenuSchema.CONTRACT_DESKS.getValue(6))
            val deposits = layout.region(ContractsMenuSchema.CONTRACT_DEPOSIT).map { it.index }
            val staged = listOf(
                deposits[0] to ItemStack(Material.GLOW_BERRIES, 64),
                deposits[1] to ItemStack(Material.BROWN_MUSHROOM, 64),
                deposits[2] to ItemStack(Material.BROWN_MUSHROOM, 64),
            )
            staged.forEach { (slot, item) ->
                inventoryView.setCursor(item)
                server.pluginManager.callEvent(InventoryClickEvent(inventoryView, InventoryType.SlotType.CONTAINER,
                    slot, ClickType.LEFT, InventoryAction.PLACE_ALL))
                server.scheduler.performTicks(1)
                top.getItem(slot) shouldBe item
            }

            val button = top.getItem(layout.slot("sell").index)!!
            button.assertDeskTooltip()
            button.plainDisplayName().contains("Продать доступные товары") shouldBe true
            val lore = button.itemMeta.lore().orEmpty()
            val plain = lore.map(PlainTextComponentSerializer.plainText()::serialize)
            plain.takeWhile { it.isBlank() }.size shouldBe 1
            plain.count { it.isBlank() } shouldBe 3
            val berriesIndex = lore.indices.single { lore[it].containsTranslation(Material.GLOW_BERRIES.translationKey()) }
            val mushroomIndex = lore.indices.single { lore[it].containsTranslation(Material.BROWN_MUSHROOM.translationKey()) }
            berriesIndex shouldBe 1
            plain[berriesIndex].startsWith("•") shouldBe true
            plain[berriesIndex].contains("64") shouldBe true
            plain[berriesIndex + 1].contains("Можно сдать сейчас") shouldBe true
            plain[berriesIndex + 2].isBlank() shouldBe true
            mushroomIndex shouldBe berriesIndex + 3
            plain[mushroomIndex].startsWith("•") shouldBe true
            plain[mushroomIndex].contains("128") shouldBe true
            plain[mushroomIndex + 1].contains("Ваш лимит по заказу исчерпан") shouldBe true
            plain[mushroomIndex + 2].isBlank() shouldBe true
            plain.last().startsWith("[▶] ЛКМ — сдать доступные товары") shouldBe true
            plain.none { it.startsWith("Страница ") } shouldBe true
            submitCalls shouldBe 0
        } finally {
            NpcContractDepositGui.shutdown()
            unmockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
            unmockkStatic(ContractsManager::class)
            ContractsMenus.close()
        }
    }

    @Test
    fun `Mateo quotes mixed harvest together and never includes vanilla apples in the receipt`() {
        val player = server.addPlayer()
        val harvest = foodOrder(10, "food_custom_harvest", PaperContractItems.CUSTOM_HARVEST, "Урожай с грядок")
        val orders = listOf(harvest.copy(minSubmissionQuantity = 4),
            foodOrder(0, "food_apple", "minecraft:apple", "Свежие яблоки"),
            foodOrder(10, "food_custom_catch", PaperContractItems.CUSTOM_CATCH, "Улов со спавна"))
        withHarvest(paper) {
            mockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
            mockkStatic(ContractsManager::class)
            try {
                server.scheduler.cancelTasks(plugin)
                NpcContractDepositGui.start(offlinePlayers = PaperOfflinePlayerData(dataRoot))
                every { NativePaperPlayerDataPersistence.persist(player) } returns Unit
                every { ContractOriginGate.canSubmit(player, "food_orders") } returns true
                every { ContractsManager.currentPlayerViews(player.uniqueId, "food_orders", any(), any()) } returns orders
                every { ContractsManager.quote(player, any(), any()) } answers {
                    if (secondArg<String>() == harvest.contract.id && thirdArg<Int>() == 5)
                        ContractSubmissionQuote(harvest.contract.id, 1000, player.uniqueId.toString(), 5, 500, 0, 1500)
                    else null
                }
                every { ContractsManager.submit(player, any(), null, any()) } answers {
                    val prepared = arg<PreparedContractInventory>(3)
                    prepared.payloads.map { it.quantity } shouldBe listOf(2, 3)
                    runBlocking { prepared.removeExact() } shouldBe ContractInventoryMutation.Confirmed
                    CompletableFuture.completedFuture(ContractSubmissionOutcome.Committed(
                        ContractSubmissionReceipt("produce-sale", player.uniqueId.toString(), 5, 500, 1600)))
                }
                NpcContractDepositGui.open(player, "food_orders")
                val view = player.openInventory
                val top = view.topInventory
                top.getItem(0)!!.assertDeskTooltip()
                top.getItem(0)!!.plainLore().any { "любого качества" in it } shouldBe true
                top.getItem(2)!!.type shouldBe Material.COD
                top.getItem(2)!!.plainLore().any { "любого размера" in it } shouldBe true
                val geometry = ContractDeskLayout.calculate(orders.size)
                val apples = ItemStack(Material.APPLE, 7)
                listOf(apples, crop("customcrops:cabbage", 2), crop("customcrops:strawberry_golden_star", 3))
                    .zip(geometry.depositSlots).forEach { (item, slot) ->
                        view.setCursor(item)
                        server.pluginManager.callEvent(InventoryClickEvent(view, InventoryType.SlotType.CONTAINER,
                            slot, ClickType.LEFT, InventoryAction.PLACE_ALL))
                        server.scheduler.performTicks(1)
                        top.getItem(slot) shouldBe item
                    }
                fun button() = requireNotNull(top.getItem(geometry.saleSlot))
                button().plainDisplayName() shouldBe "Продать доступные товары"
                button().plainLore().any { "К сдаче: Урожай с грядок × 5" in it } shouldBe true
                server.pluginManager.callEvent(InventoryClickEvent(view, InventoryType.SlotType.CONTAINER,
                    geometry.saleSlot, ClickType.LEFT, InventoryAction.PICKUP_ALL))
                server.scheduler.performTicks(5)
                verify(exactly = 1) { ContractsManager.submit(player, any(), null, any()) }
                button().plainLore().any { "Сдано: Урожай с грядок × 5" in it } shouldBe true
                top.getItem(geometry.depositSlots.first()) shouldBe apples
                player.closeInventory()
                player.inventory.storageContents.filterNotNull() shouldBe listOf(apples)
            } finally {
                NpcContractDepositGui.shutdown()
                unmockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
                unmockkStatic(ContractsManager::class)
            }
        }
    }

    @Test
    fun `partial mushroom sale reports accepted payout and capped remainder then resets on new input`() {
        val player = server.addPlayer()
        var playerRemaining = 10L
        var submitCalls = 0
        mockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
        every { NativePaperPlayerDataPersistence.persist(player) } returns Unit
        mockkStatic(ContractsManager::class)
        try {
            server.scheduler.cancelTasks(plugin)
            NpcContractDepositGui.start(offlinePlayers = PaperOfflinePlayerData(dataRoot))
            every { ContractOriginGate.canSubmit(player, "food_orders") } returns true
            every { ContractsManager.currentPlayerViews(player.uniqueId, "food_orders", any(), any()) } answers {
                listOf(foodOrder(playerRemaining = playerRemaining))
            }
            every { ContractsManager.quote(player, any(), any()) } answers {
                val quantity = minOf(thirdArg<Int>().toLong(), playerRemaining).toInt()
                if (quantity == 0) null else ContractSubmissionQuote(
                    secondArg(), 1_000, player.uniqueId.toString(), quantity, quantity * 100L, 0, 1_500,
                )
            }
            every { ContractsManager.submit(player, any(), null, any()) } answers {
                submitCalls++
                val quote = secondArg<ContractSubmissionQuote>()
                val prepared = arg<PreparedContractInventory>(3)
                runBlocking { prepared.removeExact() } shouldBe ContractInventoryMutation.Confirmed
                playerRemaining -= quote.quantity
                CompletableFuture.completedFuture(ContractSubmissionOutcome.Committed(
                    ContractSubmissionReceipt("mushroom-sale", player.uniqueId.toString(), quote.quantity.toLong(),
                        quote.payoutMinor, 1_600),
                ))
            }
            player.inventory.setItem(0, ItemStack(Material.BROWN_MUSHROOM, 64))
            NpcContractDepositGui.open(player, "food_orders")
            val inventoryView = player.openInventory
            val top = inventoryView.topInventory
            val layout = ContractsMenus.current().catalog.require(ContractsMenuSchema.CONTRACT_DESKS.getValue(6))
            val deposits = layout.region(ContractsMenuSchema.CONTRACT_DEPOSIT).map { it.index }
            inventoryView.setCursor(ItemStack(Material.BROWN_MUSHROOM, 16))
            server.pluginManager.callEvent(InventoryClickEvent(inventoryView, InventoryType.SlotType.CONTAINER,
                deposits[0], ClickType.LEFT, InventoryAction.PLACE_ALL))
            server.scheduler.performTicks(1)
            top.getItem(deposits[0]) shouldBe ItemStack(Material.BROWN_MUSHROOM, 16)

            server.pluginManager.callEvent(InventoryClickEvent(inventoryView, InventoryType.SlotType.CONTAINER,
                layout.slot("sell").index, ClickType.LEFT, InventoryAction.PICKUP_ALL))
            server.scheduler.performTicks(5)
            submitCalls shouldBe 1
            val button = top.getItem(layout.slot("sell").index)!!
            button.assertDeskTooltip()
            button.plainDisplayName().contains("Сдано частично") shouldBe true
            button.plainDisplayName().contains("+10") shouldBe true
            button.itemMeta.lore().orEmpty().any { line ->
                line.containsTranslation(Material.BROWN_MUSHROOM.translationKey()) &&
                    PlainTextComponentSerializer.plainText().serialize(line).contains("10")
            } shouldBe true
            button.itemMeta.lore().orEmpty().any { line ->
                line.containsTranslation(Material.BROWN_MUSHROOM.translationKey()) &&
                    PlainTextComponentSerializer.plainText().serialize(line).contains("6")
            } shouldBe true
            button.plainLore().any { it.contains("Ваш лимит по заказу исчерпан") } shouldBe true
            ContractDeskStorage(player, "food_orders", { false }).snapshot()[0] shouldBe ItemStack(Material.BROWN_MUSHROOM, 6)
            player.inventory.getItem(0) shouldBe ItemStack(Material.BROWN_MUSHROOM, 64)

            inventoryView.setCursor(ItemStack(Material.BROWN_MUSHROOM, 2))
            server.pluginManager.callEvent(InventoryClickEvent(inventoryView, InventoryType.SlotType.CONTAINER,
                deposits[1], ClickType.LEFT, InventoryAction.PLACE_ALL))
            server.scheduler.performTicks(1)
            top.getItem(deposits[1]) shouldBe ItemStack(Material.BROWN_MUSHROOM, 2)
            top.getItem(layout.slot("sell").index)!!.plainDisplayName().contains("Сдано частично") shouldBe false
            ContractDeskStorage(player, "food_orders", { false }).snapshot()[1] shouldBe ItemStack(Material.BROWN_MUSHROOM, 2)
            submitCalls shouldBe 1
        } finally {
            NpcContractDepositGui.shutdown()
            unmockkObject(ContractOriginGate, NativePaperPlayerDataPersistence)
            unmockkStatic(ContractsManager::class)
            ContractsMenus.close()
        }
    }
}

private fun foodOrder(
    playerRemaining: Long,
    id: String = "mushroom-order",
    itemKey: String = "minecraft:brown_mushroom",
    displayName: String = "Коричневые грибы",
    playerCap: Long = 10,
): ResourceContractPlayerView {
    val definition = ResourceContractDefinition(
        id = id,
        displayName = displayName,
        itemKey = itemKey,
        funding = ContractFunding.SERVER_ENVELOPE,
        windowStartsAt = 1_000,
        windowEndsAt = Long.MAX_VALUE,
        payoutMinorPerUnit = 100,
        budgetMinor = 500_000,
        targetQuantity = 1_536,
        perPlayerQuantityCap = playerCap,
        maxSubmissionQuantity = 1_536,
        group = "food_orders",
    )
    return ResourceContractPlayerView(
        contract = ResourceContractView(
            id = definition.id,
            displayName = definition.displayName,
            itemKey = definition.itemKey,
            funding = definition.funding.label,
            status = ContractStatus.OPEN.label,
            windowStartsAt = definition.windowStartsAt,
            windowEndsAt = definition.windowEndsAt,
            payoutMinorPerUnit = definition.payoutMinorPerUnit,
            budgetMinor = definition.budgetMinor,
            spentMinor = 0,
            reservedMinor = 0,
            targetQuantity = definition.targetQuantity,
            acceptedQuantity = 0,
            reservedQuantity = 0,
            remainingQuantity = definition.targetQuantity,
            contributors = 0,
            group = definition.group,
        ),
        minSubmissionQuantity = 1,
        maxSubmissionQuantity = definition.maxSubmissionQuantity,
        perPlayerQuantityCap = definition.perPlayerQuantityCap,
        playerAcceptedQuantity = definition.perPlayerQuantityCap - playerRemaining,
        playerReservedQuantity = 0,
        playerRemainingQuantity = playerRemaining,
        playerPayoutMinorPerUnit = definition.payoutMinorPerUnit,
        capBasisPoints = 10_000,
        payoutBasisPoints = 10_000,
        pricingDefinition = definition,
        pricingSupply = 0,
        pricingAt = 1_500,
    )
}

private fun ItemStack.plainDisplayName(): String =
    PlainTextComponentSerializer.plainText().serialize(requireNotNull(itemMeta.displayName()))

private fun ItemStack.plainLore(): List<String> =
    itemMeta.lore().orEmpty().map(PlainTextComponentSerializer.plainText()::serialize)

private fun ItemStack.assertDeskTooltip() {
    requireNotNull(itemMeta.displayName()).decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE
    val lines = itemMeta.lore().orEmpty()
    lines.forEach { it.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE }
    val plain = lines.map(PlainTextComponentSerializer.plainText()::serialize)
    if (plain.isNotEmpty()) {
        plain.first().isBlank() shouldBe true
        plain.getOrNull(1)?.isBlank() shouldBe false
        plain.last().isBlank() shouldBe false
        plain.zipWithNext().none { (first, second) -> first.isBlank() && second.isBlank() } shouldBe true
    }
}

private fun Component.containsTranslation(key: String): Boolean =
    (this as? TranslatableComponent)?.key() == key || children().any { it.containsTranslation(key) }
