package ru.arc.contracts

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import io.papermc.paper.connection.PlayerGameConnection
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.ComponentIteratorType
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockbukkit.mockbukkit.ServerMock
import org.mockbukkit.mockbukkit.entity.PlayerMock
import ru.arc.config.ConfigManager
import ru.arc.core.PaperArcRuntime
import ru.arc.core.Tasks
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.player.PaperOfflinePlayerData
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.nio.file.Files
import java.nio.file.Path

class ContractInventoryOffersGuiTest {
    private class Reader(server: ServerMock) : PlayerMock(server, "Seller") {
        var pack = Status.SUCCESSFULLY_LOADED
        var closes = 0
        override fun getResourcePackStatus() = pack
        override fun closeDialog() { closes++ }
    }

    private lateinit var paper: MockBukkitTestRuntime
    private lateinit var player: Reader
    private lateinit var dialogs: PaperDialogRuntime
    private lateinit var screen: PaperDialogScreen
    private lateinit var keyPrefix: String
    private lateinit var commands: ContractsCommands
    private val plain = PlainTextComponentSerializer.plainText()
    private var serverName = "spawn"
    private var active: String? = null
    private var ready = true
    private var orders = listOf(
        order("food_orders", "apple", "Свежие яблоки", 125),
        order("food_orders", "cod", "Сырая треска", 250),
        order("forge_orders", "raw_iron", "Железная руда", 750),
    )

    @BeforeEach
    fun open(@TempDir root: Path) {
        ConfigManager.clear()
        paper = MockBukkitTestRuntime.open()
        val plugin = paper.createSimplePlugin("ContractInventoryOffersGuiTest")
        PaperArcRuntime.installScheduling(plugin)
        player = Reader(paper.server).also { paper.server.addPlayer(it) }
        player.teleport(paper.addSimpleWorld(ContractOriginGate.ORIGIN_WORLD).spawnLocation)
        commands = ContractsCommands(paper.server.servicesManager)
        dialogs = ContractDialogPresenter.open(plugin, ::capture)
        mockkObject(ContractsMenus, ContractsManager, ContractsRuntime, NpcContractDepositGui, PaperOfflinePlayerData.Companion,
            ContractBuyerRoutes, ContractBuyerJourney)
        mockkStatic(ContractsManager::class)
        every { ContractsMenus.beginDialogFlow(player) } answers { dialogs.beginFlow(player) }
        every { ContractsMenus.openDialog(player, any(), any(), any()) } answers {
            dialogs.openInFlow(player, secondArg(), thirdArg(), arg(3))
        }
        every { ContractsMenus.closeDialog(player) } answers { dialogs.close(player) }
        every { ContractsManager.isAvailable() } answers { ready }
        every { ContractsManager.enabled() } returns true
        every { ContractsManager.isLeader() } answers { serverName == "spawn" }
        every { ContractsManager.submissionsEnabled() } answers { serverName == "spawn" }
        every { ContractsManager.currentPlayerViews(player.uniqueId, null, any(), any()) } answers { orders }
        every { ContractsRuntime.serverName } answers { serverName }
        every { ContractsRuntime.redis } returns null
        every { PaperOfflinePlayerData.capture(paper.server) } returns PaperOfflinePlayerData(root)
        every { NpcContractDepositGui.start(any(), any()) } returns Unit
        every { NpcContractDepositGui.shutdown() } returns Unit
        every { ContractBuyerJourney.start(player, any()) } returns Unit
        every { ContractBuyerRoutes.isActive(player, any()) } answers { active == secondArg<String>() }
        every { ContractBuyerRoutes.stop(player) } returns Unit
        Files.createDirectories(root.resolve("guis"))
        requireNotNull(javaClass.classLoader.getResourceAsStream("guis/contracts.yml")).use {
            Files.copy(it, root.resolve("guis/contracts.yml"))
        }
        NpcContractsGui.start(ConfigManager.of(root, "guis/contracts.yml"))
    }

    @AfterEach
    fun close() {
        dialogs.close()
        NpcContractsGui.shutdown()
        unmockkStatic(ContractsManager::class)
        unmockkObject(ContractsMenus, ContractsManager, ContractsRuntime, NpcContractDepositGui, PaperOfflinePlayerData.Companion,
            ContractBuyerRoutes, ContractBuyerJourney)
        Tasks.reset()
        paper.close()
        ConfigManager.clear()
    }

    @Test
    fun `one click per buyer opens a route and never grants hand-in or replays an old action`() {
        player.gameMode = GameMode.CREATIVE
        player.inventory.setItem(0, ItemStack(Material.APPLE, 3))
        player.inventory.setItem(1, ItemStack(Material.COD, 2))
        player.inventory.setItem(2, ItemStack(Material.RAW_IRON, 32))
        commands.complete(player, arrayOf("inv")) shouldBe listOf("inventory")
        commands.execute(player, arrayOf("inventory"))
        screen.id shouldBe "contracts.inventory"
        plain.serialize(screen.externalTitle) shouldBe "Что я могу продать?"
        val content = body()
        listOf("Матео", "Бар", "Свежие яблоки", "× 3", "Сырая треска", "× 2", "8,75💰",
            "Мила", "Кузница", "Железная руда", "× 32", "240💰", "примерные").forEach { content shouldContain it }
        screen.buttons.size shouldBe 3
        screen.buttons.forEach { button ->
            button.label.iterable(ComponentIteratorType.DEPTH_FIRST).count { it.font()?.asString() == "arc:dialog_button_icons" } shouldBe 1
        }
        exportContractDialog("inventory", screen)
        plain.serialize(route("Матео").tooltip) shouldContain "Сдать продукты"
        plain.serialize(route("Мила").label) shouldContain "Показать путь"
        val key = keyPrefix + route("Мила").id.value
        dispatch(key)
        dispatch(key)
        verify(exactly = 1) { ContractBuyerJourney.start(player, "forge_orders") }
        verify(exactly = 0) { NpcContractDepositGui.open(any(), any(), any()) }
        player.closes shouldBe 1
        ContractOriginGate.canSubmit(player, "forge_orders") shouldBe false
        player.inventory.getItem(2) shouldBe ItemStack(Material.RAW_IRON, 32)
    }

    @Test
    fun `five desks keep each count with its item and expose one direct action per buyer`() {
        orders = orders + listOf(
            order("guild_orders", "cobbled_deepslate", "Колотый глубинный сланец", 50),
            order("furniture_orders", "acacia_log", "Акация для мастерской", 200),
            order("furniture_orders", "string", "Нити", 75),
            order("bank_orders", "ink_sac", "Чернильные мешки", 350),
        )
        orders.forEachIndexed { index, view ->
            player.inventory.setItem(index, ItemStack(requireNotNull(PaperContractItems.material(view.contract.itemKey)), 64))
        }
        NpcContractsGui.openInventoryOffers(player)
        val text = body()
        orders.forEach { text shouldContain "${it.contract.displayName} × 64" }
        screen.buttons.size shouldBe 6
        screen.buttons.forEach { button ->
            button.label.iterable(ComponentIteratorType.DEPTH_FIRST).count { it.font()?.asString() == "arc:dialog_button_icons" } shouldBe 1
        }
        text shouldContain "Скупщик Григорий"
        BuyerDesk.GRIGORY.action shouldBe "«Продать ресурсы»"
        for (desk in BuyerDesk.entries) {
            val name = NpcContractsGui.buyerName(desk.group)
            text shouldContain "$name · ${desk.place} · "
            plain.serialize(route(name).label) shouldContain "Показать путь"
        }
        plain.serialize(route("Макар").tooltip) shouldContain "«Сдать материалы»"
        exportContractDialog("inventory-five", screen)
        press(button("book"))
        screen.buttons.first().id.value shouldBe "contracts_inventory"
        exportContractDialog("inventory-book", screen)
    }

    @Test
    fun `the workshop opens from inventory or the order book without granting a sale`() {
        val furniture = order("furniture_orders", "string", "Нити", 75)
        orders = listOf(furniture)
        every { ContractsManager.currentPlayerViews(player.uniqueId, "furniture_orders", any(), any()) } returns orders
        commands.execute(player, arrayOf("inventory"))
        press(button("book"))
        plain.serialize(button("order_0").label) shouldContain "Макар"
        plain.serialize(button("order_0").label).codePoints().anyMatch { it == 0x10A021 } shouldBe true
        press(button("order_0"))
        body() shouldContain "Макар в мебельной мастерской"
        body() shouldContain "\uE53C по Макару"
        body() shouldContain "«Сдать материалы»"
        exportContractDialog("workshop-detail", screen)
        press(button("route"))
        verify(exactly = 1) { ContractBuyerJourney.start(player, "furniture_orders") }

        player.pack = Status.DECLINED
        NpcContractsGui.openSources(player)
        press(button("source_furniture_orders"))
        plain.serialize(screen.externalTitle) shouldBe "Заказы мастерской"
        press(button("order_0"))
        body() shouldContain "ПКМ по Макару"
        body() shouldContain "«Сдать материалы»"
        ContractOriginGate.canSubmit(player, "furniture_orders") shouldBe false
        verify(exactly = 0) { NpcContractDepositGui.open(any(), any(), any()) }
    }

    @Test
    fun `survival keeps the chosen buyer and a changed quantity or a closed order renews the screen first`() {
        serverName = "survival"
        player.teleport(paper.addSimpleWorld("survival").spawnLocation)
        player.gameMode = GameMode.SURVIVAL
        player.pack = Status.DECLINED
        player.inventory.setItem(0, ItemStack(Material.APPLE, 2))
        NpcContractsGui.openInventoryOffers(player)
        plain.serialize(route("Матео").label) shouldContain "На спавн"
        body().codePoints().noneMatch { Character.getType(it) == Character.PRIVATE_USE.toInt() } shouldBe true
        exportContractDialog("inventory-survival-plain", screen)
        player.inventory.setItem(0, ItemStack(Material.APPLE, 4))
        press(route("Матео"))
        body() shouldContain "изменились"
        body() shouldContain "5💰"
        exportContractDialog("inventory-changed", screen)
        val current = orders
        orders = emptyList()
        press(route("Матео"))
        body() shouldContain "нет товаров"
        verify(exactly = 0) { ContractBuyerJourney.start(any(), any()) }
        player.closes shouldBe 0
        orders = current
        press(button("refresh"))
        press(route("Матео"))
        verify(exactly = 1) { ContractBuyerJourney.start(player, "food_orders") }
        player.closes shouldBe 1
    }

    @Test
    fun `an empty inventory and an unavailable board both keep a way back to orders`() {
        NpcContractsGui.openInventoryOffers(player)
        body() shouldContain "нет товаров"
        screen.buttons.map { it.id.value } shouldBe listOf("contracts_book", "contracts_refresh")
        exportContractDialog("inventory-empty", screen)
        ready = false
        press(button("refresh"))
        body() shouldContain "Заказы недоступны"
        body() shouldNotContain "нет товаров"
        exportContractDialog("inventory-failed", screen)
        ready = true
        press(button("book"))
        screen.id shouldBe "contracts.catalog"
        press(button("inventory"))
        screen.id shouldBe "contracts.inventory"
        player.closes shouldBe 0
    }

    @Test
    fun `a foreign menu survives repeated visits to the book and details and reopens fresh inventory on Back`() {
        val menu = paper.createSimplePlugin("OtherMenu")
        ContractDialogPresenter.open(menu, ::capture).use { main ->
            main.openRoot(player, PaperDialogScreen(
                id = "help.root", title = Component.text("Меню"), buttons = listOf(
                    PaperDialogButton(PaperDialogActionId.of("sales"), Component.text("Что я могу продать?")) {
                        commands.execute(player, arrayOf("inventory"))
                    },
                ),
            ))
            repeat(3) {
                player.inventory.clear()
                press(screen.buttons.single(), main)
                screen.id shouldBe "contracts.inventory"
                press(button("book"))
                screen.id shouldBe "contracts.catalog"
                press(button("order_0"))
                screen.id shouldBe "contracts.detail"
                plain.serialize(button("route").label) shouldContain "Показать путь"
                body() shouldContain "\uE53C"
                body() shouldContain "Сдать продукты"
                exportContractDialog("inventory-detail", screen)
                press(requireNotNull(screen.exitButton))
                screen.id shouldBe "contracts.catalog"
                player.inventory.setItem(0, ItemStack(Material.APPLE, 3))
                press(requireNotNull(screen.exitButton))
                screen.id shouldBe "contracts.inventory"
                body() shouldContain "3,75💰"
                press(requireNotNull(screen.exitButton))
                screen.id shouldBe "help.root"
            }
            player.closes shouldBe 0
        }
    }

    @Test
    fun `book counts feasible orders without a grant and a changed price blocks an obsolete detail action`() {
        player.pack = Status.DECLINED
        player.inventory.setItem(0, ItemStack(Material.COD, 3))
        val cod = orders[1]
        val generic = order("food_orders", "fish", "Любая сырая рыба", 100).let {
            it.copy(contract = it.contract.copy(itemKey = PaperContractItems.ANY_RAW_FISH))
        }
        orders = listOf(cod, generic)
        commands.execute(player, emptyArray())
        body() shouldContain "Можно сдать  1"
        press(button("inventory"))
        body() shouldContain "Сырая треска × 3"
        body() shouldNotContain "Любая сырая рыба"
        body() shouldContain "7,5💰"
        press(button("book"))
        press(button("order_0"))
        orders = listOf(cod.copy(playerPayoutMinorPerUnit = 300L))
        press(button("route"))
        body() shouldContain "Условия изменились"
        verify(exactly = 0) { ContractBuyerJourney.start(any(), any()) }
        player.closes shouldBe 0
        press(button("route"))
        verify(exactly = 1) { ContractBuyerJourney.start(player, "food_orders") }
    }

    @Test
    fun `an active route can be stopped without cancelling another route selected since the screen opened`() {
        active = "food_orders"
        player.inventory.setItem(0, ItemStack(Material.APPLE, 1))
        NpcContractsGui.openInventoryOffers(player)
        plain.serialize(route("Матео").label) shouldContain "Скрыть путь"
        active = "forge_orders"
        press(route("Матео"))
        verify(exactly = 0) { ContractBuyerRoutes.stop(any()) }
        player.closes shouldBe 0
        player.inventory.clear()
        NpcContractsGui.openInventoryOffers(player)
        body() shouldContain "нет товаров"
        plain.serialize(route("Мила").label) shouldContain "Скрыть путь"
        press(route("Мила"))
        verify(exactly = 1) { ContractBuyerRoutes.stop(player) }
        verify(exactly = 0) { ContractBuyerJourney.start(any(), any()) }
    }

    private fun capture(shown: PaperDialogScreen, prefix: String) {
        screen = shown
        keyPrefix = prefix
    }

    private fun body() = screen.body.joinToString("\n") { plain.serialize(it.text) }
    private fun route(name: String) = screen.buttons.single { plain.serialize(it.label).contains(name) }
    private fun button(id: String) = screen.buttons.single { it.id.value == "contracts_$id" }
    private fun press(button: PaperDialogButton, owner: PaperDialogRuntime = dialogs) =
        dispatch(keyPrefix + button.id.value, owner)

    private fun dispatch(key: String, owner: PaperDialogRuntime = dialogs) {
        val connection = mockk<PlayerGameConnection>()
        every { connection.player } returns player
        owner.onCustomClick(mockk {
            every { commonConnection } returns connection
            every { identifier } returns Key.key(key)
            every { dialogResponseView } returns null
        })
    }

    private fun order(group: String, item: String, name: String, price: Long) = ResourceContractPlayerView(
        contract = ResourceContractView(
            id = item, displayName = name, itemKey = "minecraft:$item", funding = ContractFunding.SERVER_ENVELOPE.label,
            status = ContractStatus.OPEN.label, windowStartsAt = 1_000L, windowEndsAt = Long.MAX_VALUE,
            payoutMinorPerUnit = price, budgetMinor = 500_000, spentMinor = 0, reservedMinor = 0,
            targetQuantity = 1_536, acceptedQuantity = 0, reservedQuantity = 0, remainingQuantity = 1_536,
            contributors = 0, group = group,
        ),
        minSubmissionQuantity = 1, maxSubmissionQuantity = 128, perPlayerQuantityCap = 128,
        playerAcceptedQuantity = 0, playerReservedQuantity = 0, playerRemainingQuantity = 128,
        playerPayoutMinorPerUnit = price, capBasisPoints = 10_000, payoutBasisPoints = 10_000,
    )
}
