package com.mo.meallog

/**
 * One food on the plate. The "base" values come from the AI app's link.
 * If you change [grams], all nutrient values scale with it.
 */
data class FoodItem(
    val name: String,
    val baseGrams: Double,
    val baseKcal: Double,
    val baseProtein: Double,
    val baseCarbs: Double,
    val baseFat: Double,
    val baseSaturatedFat: Double,
    val baseSugar: Double,
    val baseFiber: Double,
    val baseSodiumMg: Double,
) {
    var grams: Double = baseGrams

    private val factor: Double
        get() = if (baseGrams > 0.0) grams / baseGrams else 1.0

    val kcal: Double get() = baseKcal * factor
    val protein: Double get() = baseProtein * factor
    val carbs: Double get() = baseCarbs * factor
    val fat: Double get() = baseFat * factor
    val saturatedFat: Double get() = baseSaturatedFat * factor
    val sugar: Double get() = baseSugar * factor
    val fiber: Double get() = baseFiber * factor
    val sodiumMg: Double get() = baseSodiumMg * factor
}

/** [mealType] is "breakfast", "lunch", "dinner", "snack" or null when the link does not say. */
data class MealResult(
    val mealName: String,
    val items: List<FoodItem>,
    val mealType: String? = null,
)
