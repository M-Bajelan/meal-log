package com.mo.meallog

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.MealType
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Takes meals that an AI app logged through the MCP server, writes them to Health Connect,
 * then tells the server to delete them.
 *
 * Each meal's record ids come from its server id, so if anything fails half way,
 * the next sync writes the same records again instead of making copies.
 */
object MealSync {

    private const val PREFS = "settings"
    private const val KEY_URL = "server_url"
    private const val KEY_TOKEN = "app_token"
    private const val WORK_NAME = "meal-sync"

    fun serverUrl(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_URL, "").orEmpty()

    fun appToken(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TOKEN, "").orEmpty()

    fun saveSettings(context: Context, url: String, token: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_URL, url.trim().trimEnd('/'))
            .putString(KEY_TOKEN, token.trim())
            .apply()
    }

    fun isConfigured(context: Context) = serverUrl(context).isNotBlank() && appToken(context).isNotBlank()

    /** Runs a sync every 15 minutes (the shortest Android allows) when there is internet. */
    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /** Returns how many meals were saved. Throws if the server or Health Connect fails. */
    suspend fun run(context: Context): Int {
        if (!isConfigured(context)) return 0
        if (HealthConnectClient.getSdkStatus(context) != HealthConnectClient.SDK_AVAILABLE) {
            throw IOException("Health Connect is not available.")
        }
        val client = HealthConnectClient.getOrCreate(context)
        if (!HealthWriter.hasPermission(client)) {
            throw IOException("Open Meal Log once and allow Nutrition in Health Connect.")
        }

        val base = serverUrl(context)
        val token = appToken(context)
        val body = http("GET", "$base/api/meals", token, null)
        val meals = JSONObject(body).optJSONArray("meals") ?: JSONArray()

        val done = JSONArray()
        for (i in 0 until meals.length()) {
            val m = meals.getJSONObject(i)
            val id = m.getString("id")
            val meal = MealResult(
                mealName = m.optString("meal_name", "Meal"),
                items = parseItems(m.optJSONArray("items") ?: JSONArray()),
                mealType = m.optString("meal_type", "").ifBlank { null },
            )
            val eatenAt = try {
                Instant.parse(m.optString("eaten_at"))
            } catch (e: Exception) {
                Instant.now()
            }
            if (meal.items.isNotEmpty()) {
                HealthWriter.write(client, meal, mealTypeFor(meal.mealType, eatenAt), eatenAt, "mcp-$id")
            }
            done.put(id)
        }

        if (done.length() > 0) {
            http("POST", "$base/api/meals/ack", token, JSONObject().put("ids", done).toString())
        }
        return done.length()
    }

    fun mealTypeFor(type: String?, time: Instant): Int = when (type) {
        "breakfast" -> MealType.MEAL_TYPE_BREAKFAST
        "lunch" -> MealType.MEAL_TYPE_LUNCH
        "dinner" -> MealType.MEAL_TYPE_DINNER
        "snack" -> MealType.MEAL_TYPE_SNACK
        else -> {
            val hour = time.atZone(ZoneId.systemDefault()).hour
            when {
                hour < 11 -> MealType.MEAL_TYPE_BREAKFAST
                hour < 15 -> MealType.MEAL_TYPE_LUNCH
                hour in 17..21 -> MealType.MEAL_TYPE_DINNER
                else -> MealType.MEAL_TYPE_SNACK
            }
        }
    }

    private fun parseItems(arr: JSONArray): List<FoodItem> = (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        FoodItem(
            name = o.optString("name", "Food"),
            baseGrams = o.optDouble("grams", 0.0).safe(),
            baseKcal = o.optDouble("kcal", 0.0).safe(),
            baseProtein = o.optDouble("protein_g", 0.0).safe(),
            baseCarbs = o.optDouble("carbs_g", 0.0).safe(),
            baseFat = o.optDouble("fat_g", 0.0).safe(),
            baseSaturatedFat = o.optDouble("saturated_fat_g", 0.0).safe(),
            baseSugar = o.optDouble("sugar_g", 0.0).safe(),
            baseFiber = o.optDouble("fiber_g", 0.0).safe(),
            baseSodiumMg = o.optDouble("sodium_mg", 0.0).safe(),
        )
    }

    private fun Double.safe(): Double = if (isNaN() || isInfinite() || this < 0.0) 0.0 else this

    private suspend fun http(method: String, url: String, token: String, body: String?): String =
        withContext(Dispatchers.IO) {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = method
                conn.connectTimeout = 20_000
                conn.readTimeout = 30_000
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.setRequestProperty("Accept", "application/json")
                if (body != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
                if (code == 401) throw IOException("The app token is wrong. Check the server settings.")
                if (code !in 200..299) throw IOException("Server error $code")
                text
            } finally {
                conn.disconnect()
            }
        }
}

/** Background sync, run by WorkManager about every 15 minutes. */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        MealSync.run(applicationContext)
        Result.success()
    } catch (e: Exception) {
        Result.retry()
    }
}
