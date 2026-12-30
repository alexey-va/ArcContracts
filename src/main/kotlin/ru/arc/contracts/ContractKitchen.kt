package ru.arc.contracts

/** ItemsAdder food_and_produce registry. Seeds, dishes used as props and brewing items are not ingredients. */
internal object ContractKitchen {
    const val PREPARED = "arc:prepared_food"
    const val PRODUCE = "arc:produce"
    const val BREAD = "food_and_produce:bread_loaf"
    const val FRUIT = "food_and_produce:strawberry"

    private val meals = setOf(
        "apple_pie", "apple_raspberry_pie", "bacon_egg_muffin", "bacon_egg_sandwich", "banana_icecream",
        "beef_sub", "berry_pie", "blue_cupcake", "bread_loaf", "breakfast_sub", "burger_bun", "burrito",
        "candy_cane", "cereal", "cheese_bucket", "cheese_pie", "cheese_toastie", "cheeseburger",
        "chicken_fajita", "chicken_pie", "chicken_piece", "chicken_select", "chicken_sub",
        "chocolate_donut", "chocolate_icecream", "chocolate_pie", "coffee_donut", "cooked_bacon",
        "cooked_cut_fries", "cooked_hamburger_patty", "cooked_hotdog_sausage", "cooked_sausage",
        "cooked_veganburger_patty", "custard", "dark_chocolate", "fried_egg", "fries", "golden_apple_pie",
        "golden_donut", "hamburger", "honey_cooked_beef", "honey_cooked_chicken", "honey_cooked_mutton",
        "honey_cooked_porkchop", "honey_cookie", "honey_pancakes", "honey_sandwich", "honey_toastie",
        "honey_waffle", "hotdog", "hotdog_bun", "icecream_bowl", "icecream_cone", "iced_donut",
        "jam_sandwich", "kebab", "lemon_pie", "milk_chocolate", "muffin_bun", "orange_jelly", "pancakes",
        "pie_base", "pink_cupcake", "pink_ice_donut", "pitta_bread", "pizza", "pizza_base", "pizza_slice",
        "plain_donut", "plum_pie", "popcorn", "popcorn_bucket", "pork_pie", "ramen_noodles", "rice_pudding",
        "sausage_egg_muffin", "sausage_egg_sandwich", "sliced_bread", "spaghetti", "steak_pie",
        "strawberry_donut", "strawberry_icecream", "strawberry_jelly", "strawberry_pie", "sub_bun", "sushi",
        "taco", "toast", "toffee", "toffee_donut", "toffee_icecream", "toffee_pie", "tortilla",
        "turkish_delight", "vanilla_icecream", "veganburger", "waffle", "wedges", "wedges_pot",
        "white_chocolate", "xmascookie",
    )
    private val ingredients = setOf(
        "banana", "butter", "cheese_wedge", "coconut_meat", "corn_cob", "cornflour", "cut_fries", "dough", "flour",
        "gelatin", "gherkin", "golden_banana", "golden_grape", "golden_lemon", "golden_orange",
        "golden_strawberry", "grape", "icing", "jam", "lemon", "lettuce", "noodles", "oil", "olives", "onion",
        "orange", "pasta", "pepper", "pickles", "plum", "raspberry", "raw_bacon", "raw_hamburger_patty", "raw_hotdog_sausage",
        "raw_sausage", "raw_veganburger_patty", "raw_wedges", "rice", "round_cheese", "salt", "starch",
        "strawberry", "tomato", "tomato_ketchup", "tomato_puree", "vanilla_extract", "vanilla_pod", "yeast",
    )

    fun group(id: String): String? {
        if (!id.startsWith("food_and_produce:")) return null
        return when (id.substringAfter(':')) {
            in meals -> PREPARED
            in ingredients -> PRODUCE
            else -> null
        }
    }
}
