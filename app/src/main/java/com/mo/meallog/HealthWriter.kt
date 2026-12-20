package com.mo.meallog

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Mass
import java.time.Instant
import java.time.ZoneId
import kotlin.math.roundToInt

/** Writes a meal to Health Connect. Samsung Health reads it from there. */
object HealthWriter {

    val PERMISSIONS: Set<String> = setOf(HealthPermission.getWritePermission(NutritionRecord::class))

    suspend fun hasPermission(client: HealthConnectClient): Boolean =
        client.permissionController.getGrantedPermissions().containsAll(PERMISSIONS)

    /**
     * Writes one record per food. Each record has a fixed id based on [batchId], so saving the
     * same meal again (for example after you change the grams) replaces the old records
     * instead of adding copies.
     */
    suspend fun write(
        client: HealthConnectClient,
        meal: MealResult,
        mealType: Int,
        time: Instant,
        batchId: String,
    ): Int {
        val offset = ZoneId.systemDefault().rules.getOffset(time)
        val end = time.plusSeconds(60)
        val version = System.currentTimeMillis()

        val records = meal.items.withIndex()
            .filter { it.value.grams > 0.0 }
            .map { (index, item) ->
                val fat = item.fat.coerceAtLeast(0.0)
                val carbs = item.carbs.coerceAtLeast(0.0)
                NutritionRecord(
                    startTime = time,
                    startZoneOffset = offset,
                    endTime = end,
                    endZoneOffset = offset,
                    metadata = Metadata.manualEntry(
                        clientRecordId = "$batchId-$index",
                        clientRecordVersion = version,
                    ),
                    name = "${item.name} (${item.grams.roundToInt()} g)",
                    mealType = mealType,
                    energy = Energy.kilocalories(item.kcal.coerceAtLeast(0.0)),
                    protein = Mass.grams(item.protein.coerceAtLeast(0.0)),
                    totalCarbohydrate = Mass.grams(carbs),
                    sugar = Mass.grams(item.sugar.coerceIn(0.0, carbs)),
                    dietaryFiber = Mass.grams(item.fiber.coerceAtLeast(0.0)),
                    totalFat = Mass.grams(fat),
                    saturatedFat = Mass.grams(item.saturatedFat.coerceIn(0.0, fat)),
                    sodium = Mass.milligrams(item.sodiumMg.coerceAtLeast(0.0)),
                )
            }

        if (records.isNotEmpty()) client.insertRecords(records)
        return records.size
    }
}
