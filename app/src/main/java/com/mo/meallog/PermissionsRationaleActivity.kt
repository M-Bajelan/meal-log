package com.mo.meallog

import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity

/** Health Connect shows this screen when you ask why the app wants access. */
class PermissionsRationaleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val text = TextView(this).apply {
            textSize = 16f
            setPadding(pad, pad, pad, pad)
            text = """
                Meal Log – privacy

                This is a private app for one person.

                What it does:
                • It writes nutrition data (calories, protein, carbs, fat, fiber, sugar, sodium) for the meals you log into Health Connect, so Samsung Health can show them.
                • It does not read any health data.

                What leaves your phone:
                • The meal photo and your note are sent to Google's Gemini API to estimate the food and its nutrition, using your own API key.
                • Nothing else is sent anywhere. There is no account, tracking or ads.
            """.trimIndent()
        }
        setContentView(ScrollView(this).apply { addView(text) })
    }
}
