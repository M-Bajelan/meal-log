package com.mo.meallog

import java.net.URLDecoder
import java.security.MessageDigest

/**
 * Reads a meal from a "Log this meal" link made by an AI app.
 *
 * Link format (the meal data is after the #, so it never reaches a web server):
 *   https://m-bajelan.github.io/log/#meal=Chicken_rice_bowl&type=lunch&items=ITEM;ITEM
 * The fallback page reopens the app with the same data after a ?:
 *   meallog://log?meal=...&type=...&items=...
 *
 * ITEM = name,grams,kcal,protein_g,carbs_g,fat_g,saturated_fat_g,sugar_g,fiber_g,sodium_mg
 * Names use _ for spaces.
 *
 * This file uses only plain Java/Kotlin, so it can be tested without Android.
 */
object MealLink {

    const val BASE_URL = "https://m-bajelan.github.io/log/"

    val INSTRUCTION = """
        When I send you a meal (a photo, a voice note or text), do this:

        1. List every food as its own item, including cooking oil, butter, sauces and drinks. My note is the most reliable source: if I give a weight, use it. Estimate grams as eaten (cooked weight). Use size cues: a dinner plate is about 26 cm, a fork about 19 cm.
        2. For each item, calculate kcal, protein, carbs, fat, saturated fat, sugar, fiber (grams) and sodium (mg) from standard food data (USDA or NEVO).
        3. Show a short table of the items and the total.
        4. End with ONE link, written as a markdown link with the text "Log this meal", in exactly this format, with no spaces anywhere in it:
        $BASE_URL#meal=NAME&type=TYPE&items=ITEM;ITEM;ITEM
        - NAME: short meal name, _ instead of spaces.
        - TYPE: breakfast, lunch, dinner or snack.
        - ITEM: name,grams,kcal,protein,carbs,fat,saturated_fat,sugar,fiber,sodium_mg
        - In names use only letters, numbers and _ (no spaces, commas, semicolons, & or #).
        - Numbers only, no units, a dot for decimals.
        Example:
        $BASE_URL#meal=Chicken_and_rice&type=lunch&items=Chicken_thigh_grilled,150,290,30,0,18,5,0,0,400;White_rice_boiled,200,260,5.4,57,0.6,0.2,0.1,0.8,2;Olive_oil,10,88,0,0,10,1.4,0,0,0
    """.trimIndent()

    val SAMPLE_LINK = BASE_URL +
        "#meal=Sample_chicken_and_rice&type=lunch&items=" +
        "Chicken_thigh_grilled,150,290,30,0,18,5,0,0,400;" +
        "White_rice_boiled,200,260,5.4,57,0.6,0.2,0.1,0.8,2;" +
        "Olive_oil,10,88,0,0,10,1.4,0,0,0"

    /** Returns the meal data part of a link: the part after # or, if not there, after ?. */
    fun payload(link: String): String {
        val afterHash = link.substringAfter('#', "")
        if (afterHash.contains("items=")) return afterHash
        val query = link.substringAfter('?', "").substringBefore('#')
        if (query.contains("items=")) return query
        throw IllegalArgumentException("The link has no meal data.")
    }

    fun parse(payload: String): MealResult {
        val fields = HashMap<String, String>()
        for (part in payload.split('&')) {
            val key = part.substringBefore('=').trim().lowercase().removePrefix("amp;")
            if (key.isEmpty()) continue
            fields[key] = decode(part.substringAfter('=', ""))
        }

        val items = fields["items"].orEmpty()
            .split(';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { parseItem(it) }
        if (items.isEmpty()) throw IllegalArgumentException("The link has no foods in it.")

        val type = fields["type"]?.trim()?.lowercase()
            ?.takeIf { it in listOf("breakfast", "lunch", "dinner", "snack") }

        return MealResult(
            mealName = cleanName(fields["meal"]).ifEmpty { "Meal" },
            items = items,
            mealType = type,
        )
    }

    /**
     * A short id made from the link's data. The same link always gives the same id,
     * so tapping a link twice replaces the meal instead of adding it twice.
     */
    fun id(payload: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun parseItem(text: String): FoodItem? {
        val parts = text.split(',')
        val name = cleanName(parts[0])
        if (name.isEmpty()) return null
        fun num(i: Int): Double {
            val v = parts.getOrNull(i)?.trim()?.toDoubleOrNull() ?: 0.0
            return if (v.isNaN() || v.isInfinite() || v < 0.0) 0.0 else v
        }
        val item = FoodItem(
            name = name,
            baseGrams = num(1),
            baseKcal = num(2),
            baseProtein = num(3),
            baseCarbs = num(4),
            baseFat = num(5),
            baseSaturatedFat = num(6),
            baseSugar = num(7),
            baseFiber = num(8),
            baseSodiumMg = num(9),
        )
        return if (item.baseGrams > 0.0 || item.baseKcal > 0.0) item else null
    }

    private fun cleanName(raw: String?): String =
        raw.orEmpty().replace('_', ' ').replace(Regex("\\s+"), " ").trim()

    private fun decode(value: String): String = try {
        URLDecoder.decode(value, "UTF-8")
    } catch (e: IllegalArgumentException) {
        value
    }
}
