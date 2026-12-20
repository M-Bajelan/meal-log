package com.mo.meallog

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Sends the photo and your note to Gemini and gets back a list of foods with grams and nutrients. */
class GeminiClient(private val apiKey: String, private val model: String) {

    suspend fun analyze(imageJpeg: ByteArray?, note: String): MealResult = withContext(Dispatchers.IO) {
        val parts = JSONArray()
        parts.put(JSONObject().put("text", buildPrompt(note, imageJpeg != null)))
        if (imageJpeg != null) {
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", Base64.encodeToString(imageJpeg, Base64.NO_WRAP))
                )
            )
        }

        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("responseSchema", responseSchema())
            )

        val modelPath = URLEncoder.encode(model.trim(), "UTF-8")
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$modelPath:generateContent")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 30_000
            conn.readTimeout = 120_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("x-goog-api-key", apiKey.trim())
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                throw IOException("Gemini error $code: ${errorMessage(text)}")
            }
            parseResponse(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun buildPrompt(note: String, hasPhoto: Boolean): String {
        val noteText = if (note.isBlank()) "(no note)" else note
        val photoLine = if (hasPhoto) {
            "You get a photo of the meal and a note from the person who ate it."
        } else {
            "There is no photo. Use only the note from the person who ate it."
        }
        return """
            You are a careful dietitian. Estimate the nutrition of ONE meal that one person ate.
            $photoLine
            The note may come from voice typing, so it can have small errors. It can be in any language.

            Rules:
            1. The note is the most reliable source. If it gives a weight, a count, an ingredient or a cooking
               method, use it exactly. Use the photo for everything the note does not say.
            2. List every separate food as its own item. Include things that are easy to miss: cooking oil
               or butter used in cooking, sauces, dressings, cheese, bread, drinks in the note.
            3. Estimate the weight in grams of each item as eaten (cooked weight for cooked food).
               Use size cues: a dinner plate is about 26 cm wide, a fork about 19 cm, a tablespoon is 15 ml.
               Think about the height and density of the food, not only the area it covers.
            4. Calculate the nutrients for that weight from standard food data (USDA or the Dutch NEVO table).
               Make kcal match the macros (about 4 kcal per gram of protein or carbs, 9 per gram of fat).
            5. If something is unclear, give your single best estimate and set confidence to "low". No ranges.
            6. Item names: short, in English, with the cooking method, e.g. "Chicken thigh, grilled".
            7. meal_name: a short name for the whole meal.
            8. notes: one short sentence about the biggest doubt in your estimate, or an empty string.

            Note from the person:
            $noteText
        """.trimIndent()
    }

    private fun responseSchema(): JSONObject {
        fun num() = JSONObject().put("type", "NUMBER")
        fun str() = JSONObject().put("type", "STRING")

        val itemFields = listOf(
            "grams", "kcal", "protein_g", "carbs_g", "fat_g",
            "saturated_fat_g", "sugar_g", "fiber_g", "sodium_mg"
        )
        val itemProps = JSONObject().put("name", str())
        itemFields.forEach { itemProps.put(it, num()) }
        itemProps.put(
            "confidence",
            str().put("enum", JSONArray().put("high").put("medium").put("low"))
        )
        val itemRequired = JSONArray().put("name")
        itemFields.forEach { itemRequired.put(it) }
        itemRequired.put("confidence")

        val item = JSONObject()
            .put("type", "OBJECT")
            .put("properties", itemProps)
            .put("required", itemRequired)

        return JSONObject()
            .put("type", "OBJECT")
            .put(
                "properties",
                JSONObject()
                    .put("meal_name", str())
                    .put("items", JSONObject().put("type", "ARRAY").put("items", item))
                    .put("notes", str())
            )
            .put("required", JSONArray().put("meal_name").put("items").put("notes"))
    }

    private fun parseResponse(raw: String): MealResult {
        val root = JSONObject(raw)
        val candidates = root.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            val reason = root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            throw IOException("Gemini gave no answer. $reason".trim())
        }
        val parts = candidates.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts")
            ?: throw IOException("Gemini answer was empty.")

        val text = StringBuilder()
        for (i in 0 until parts.length()) {
            val p = parts.getJSONObject(i)
            if (!p.optBoolean("thought", false)) text.append(p.optString("text"))
        }
        return parseMealJson(text.toString())
    }

    companion object {
        /** Turns the JSON text from the model into a [MealResult]. Kept separate so it is easy to test. */
        fun parseMealJson(text: String): MealResult {
            val clean = text.trim()
                .removePrefix("```json").removePrefix("```")
                .removeSuffix("```")
                .trim()
            val json = JSONObject(clean)
            val arr = json.optJSONArray("items") ?: JSONArray()
            val items = (0 until arr.length()).map { i ->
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
                    confidence = o.optString("confidence", "medium"),
                )
            }
            if (items.isEmpty()) throw IOException("No food was found. Try a clearer photo or add a note.")
            return MealResult(
                mealName = json.optString("meal_name", "Meal"),
                items = items,
                notes = json.optString("notes", ""),
            )
        }

        private fun Double.safe(): Double = if (isNaN() || isInfinite() || this < 0.0) 0.0 else this

        private fun errorMessage(body: String): String = try {
            JSONObject(body).getJSONObject("error").getString("message")
        } catch (e: Exception) {
            body.take(300)
        }
    }
}
