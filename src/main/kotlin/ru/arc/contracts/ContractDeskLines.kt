package ru.arc.contracts

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextDecoration
import ru.arc.paper.menu.DialogTextLayout

private val counterLines = mapOf(
    "forge_orders" to listOf("Горн гудит!", "Есть работёнка!", "Подбросим жару?"),
    "bank_orders" to listOf("Есть дело!", "Счёты щёлкают!", "Сверим счёт?"),
    "guild_orders" to listOf("Есть дельце!", "На пару слов?", "Есть работёнка!"),
    "food_orders" to listOf("Кухня зовёт!", "Всё кипит!", "Ух, как пахнет!"),
)
private val barbs = mapOf(
    "forge_orders" to listOf("Жопу подковать?", "Тебя в слитки?"),
    "bank_orders" to listOf("В долг? А хрен!", "Зевки в залог?"),
    "guild_orders" to listOf("Нанять столбом?", "Топор для понта?"),
    "food_orders" to listOf("Тебя на фарш?", "Не сожри заказ!"),
)
private val requests = listOf("Я покупаю", "Ищу", "Принеси", "Мне бы", "Куплю", "Заберу")
private val matches = listOf("Вижу", "Куплю", "Мне бы", "Заберу", "Я покупаю", "Беру")

/** Use the account name as literal text. Never parse nicknames, prefixes or player formatting. */
internal fun deskSalute(name: String): String {
    if (name.length !in 1..16 || !name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' }) {
        return "Эй, подходи!"
    }
    val full = "Эй, $name!"
    val width = DialogTextLayout.naturalWidth(Component.text(full).decorate(TextDecoration.BOLD))
    return if (width != null && width <= ContractRequestBubble.MAX_LINE_WIDTH) full else "$name!"
}

internal fun deskAside(group: String, supplied: Boolean, round: Long, name: String, offset: Int): String {
    if (round == 0L) return deskSalute(name)
    // At most one jab per seven asides (21 beats). Never at the first greeting or in a purchase prompt.
    if ((round + offset) % 7L == 0L) {
        barbs[group]?.let { return it[((round + offset) / 7L % it.size).toInt()] }
    }
    val lines = counterLines[group]
    return when ((round % 6).toInt()) {
        0 -> if (supplied) "Снова за делом?" else "Эй, подходи!"
        2 -> if (supplied) "За груз спасибо!" else "Есть минутка?"
        4 -> if (supplied) "Ещё партия?" else "Выручишь?"
        else -> lines?.get((round % 6).toInt() / 2) ?: "Есть работёнка!"
    }
}

internal fun requestVerb(order: Long): String = requests[(order % requests.size).toInt()]

internal fun heldRequest(beat: Long, supplied: Boolean): String =
    if (supplied && beat % 3 == 1L) "Ещё куплю" else matches[((beat - beat / 3) % matches.size).toInt()]
