package ru.arc.contracts

import net.kyori.adventure.text.Component
import ru.arc.paper.menu.DialogTextLayout

private class DeskVoice(val request: String, val returning: String, vararg val asides: String)

private val desks = mapOf(
    "forge_orders" to DeskVoice(
        "Кузнице бы", "Снова к горну?",
        "Слышишь звон?", "Клинок на закалку.", "Берегись искр.", "Где мои клещи?",
    ),
    "bank_orders" to DeskVoice(
        "В палату бы", "Вот твоя запись.",
        "Сверим по книге?", "Клякса. Опять.", "Дай найду печать.", "Так, где мы были?",
    ),
    "guild_orders" to DeskVoice(
        "Гильдии бы", "Снова с грузом?",
        "Что везёшь?", "Список в два локтя.", "В один воз влезет?", "Чей тут ящик?",
    ),
    "food_orders" to DeskVoice(
        "На кухню бы", "С кухни спасибо!",
        "Просят добавки.", "На весь зал варю.", "Что у нас к обеду?", "Опять всё съели!",
    ),
    "furniture_orders" to DeskVoice(
        "Для мебели", "Снова у станка?",
        "Где рубанок?", "Ещё один стул.", "Пора за верстак.", "Пахнет сосной.",
    ),
)
private val otherDesk = DeskVoice("Мне бы", "Снова с грузом?", "Покажу заказы?", "Что везёшь?")
private val requests = listOf("Куплю", "Ещё ищу", "Возьму")
private val matches = listOf("Как раз ищу", "Мне бы", "А вот и", "Заберу")
private val repeatMatches = listOf("Возьму ещё", "Снова куплю", "Мне бы ещё", "Приму ещё")

/** Use the account name as literal text. Never parse nicknames, prefixes or player formatting. */
internal fun deskSalute(name: String, supplied: Boolean): String {
    if (name.length !in 1..16 || !name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' }) {
        return if (supplied) "А вот и ты!" else "Здравствуй!"
    }
    val full = if (supplied) "А вот и $name!" else "Привет, $name!"
    val width = DialogTextLayout.naturalWidth(Component.text(full))
    return if (width != null && width <= ContractRequestBubble.MAX_LINE_WIDTH) full else "$name!"
}

internal fun deskAside(group: String, supplied: Boolean, round: Long, name: String, offset: Int): String {
    if (round == 0L) return deskSalute(name, supplied)
    val voice = desks[group] ?: otherDesk
    if (round == 1L && supplied) return voice.returning
    return voice.asides[((round - 1 + offset) % voice.asides.size).toInt()]
}

internal fun requestVerb(group: String, order: Long): String {
    val index = (order % (requests.size + 1)).toInt()
    return if (index == 0) (desks[group] ?: otherDesk).request else requests[index - 1]
}

internal fun heldRequest(order: Long, supplied: Boolean): String {
    val lines = if (supplied) repeatMatches else matches
    return lines[(order % lines.size).toInt()]
}
