package com.mo.meallog

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.records.MealType
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalTime
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Opens from a "Log this meal" link made by an AI app (Gemini, ChatGPT, Claude, Muse...),
 * shows the foods, and writes them to Health Connect. Samsung Health reads them from there.
 * The app has no internet access and stores nothing of its own.
 */
class MainActivity : ComponentActivity() {

    private lateinit var prefs: SharedPreferences

    private var meal: MealResult? = null
    private var mealTime: Instant = Instant.now()
    private var batchId: String = ""

    private lateinit var progress: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var resultSection: LinearLayout
    private lateinit var mealNameText: TextView
    private lateinit var mealTypeSpinner: Spinner
    private lateinit var itemsBox: LinearLayout
    private lateinit var totalsText: TextView
    private lateinit var saveButton: Button
    private lateinit var openShealthButton: Button

    private val mealTypes = listOf(
        Triple("Breakfast", "breakfast", MealType.MEAL_TYPE_BREAKFAST),
        Triple("Lunch", "lunch", MealType.MEAL_TYPE_LUNCH),
        Triple("Dinner", "dinner", MealType.MEAL_TYPE_DINNER),
        Triple("Snack", "snack", MealType.MEAL_TYPE_SNACK),
    )

    private lateinit var syncStatusText: TextView

    /** What to do after the Health Connect permission dialog: save the shown meal, or sync. */
    private var syncAfterPermission = false

    private val requestHealthPermission =
        registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
            if (granted.containsAll(HealthWriter.PERMISSIONS)) {
                if (syncAfterPermission) syncNow(quiet = false) else save()
            } else {
                setStatus("Health Connect permission was not given, so nothing was saved.")
            }
            syncAfterPermission = false
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("settings", MODE_PRIVATE)
        setContentView(buildUi())
        if (MealSync.isConfigured(this)) MealSync.schedule(this)
        if (savedInstanceState == null) handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (MealSync.isConfigured(this)) syncNow(quiet = true)
    }

    // ---- Server sync (meals an AI app logged through MCP) ----

    private fun syncNow(quiet: Boolean) {
        if (!MealSync.isConfigured(this)) {
            showServerSettings()
            return
        }
        if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
            syncStatusText.text = "Health Connect is not available on this phone."
            return
        }
        val client = HealthConnectClient.getOrCreate(this)
        lifecycleScope.launch {
            val allowed = try {
                HealthWriter.hasPermission(client)
            } catch (e: Exception) {
                false
            }
            if (!allowed) {
                if (quiet) {
                    syncStatusText.text = "Tap Sync now to allow Health Connect."
                } else {
                    syncAfterPermission = true
                    requestHealthPermission.launch(HealthWriter.PERMISSIONS)
                }
                return@launch
            }
            syncStatusText.text = "Syncing…"
            syncStatusText.text = try {
                val count = MealSync.run(this@MainActivity)
                if (count == 0) "Up to date. No new meals from your AI apps."
                else "Saved $count new meal(s) from your AI apps to Samsung Health."
            } catch (e: Exception) {
                "Sync failed: ${e.message}"
            }
        }
    }

    private fun showServerSettings() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        box.addView(TextView(this).apply { text = "Server address" })
        val urlInput = EditText(this).apply {
            setText(MealSync.serverUrl(this@MainActivity))
            hint = "https://meal-log-mcp.<you>.workers.dev"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        box.addView(urlInput)
        box.addView(TextView(this).apply {
            text = "App token"
            setPadding(0, dp(12), 0, 0)
        })
        val tokenInput = EditText(this).apply {
            setText(MealSync.appToken(this@MainActivity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine(true)
        }
        box.addView(tokenInput)

        android.app.AlertDialog.Builder(this)
            .setTitle("Meal Log server")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                MealSync.saveSettings(this, urlInput.text.toString(), tokenInput.text.toString())
                if (MealSync.isConfigured(this)) {
                    MealSync.schedule(this)
                    syncNow(quiet = false)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    // ---- Link handling ----

    private fun handleIntent(intent: Intent?) {
        val link = intent?.data?.toString() ?: return
        openLink(link, autoSave = prefs.getBoolean(KEY_AUTOSAVE, true))
    }

    private fun openLink(link: String, autoSave: Boolean) {
        try {
            val payload = MealLink.payload(link)
            showResult(MealLink.parse(payload), MealLink.id(payload))
            if (autoSave) {
                save()
            } else {
                setStatus("Check the grams, then tap Save.")
            }
        } catch (e: Exception) {
            setStatus("I could not read a meal from this link. ${e.message ?: ""}")
        }
    }

    // ---- UI ----

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(32))
        }

        // Sync with the MCP server
        root.addView(TextView(this).apply {
            text = "From your AI apps"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
        }, matchWrap())
        syncStatusText = TextView(this).apply {
            textSize = 15f
            text = if (MealSync.isConfigured(this@MainActivity)) "Checks for new meals every 15 minutes."
            else "Not connected to a server yet. Tap Server settings."
        }
        root.addView(syncStatusText, matchWrap().apply { topMargin = dp(4) })
        val syncRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        syncRow.addView(Button(this).apply {
            text = "Sync now"
            setOnClickListener { syncNow(quiet = false) }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        syncRow.addView(Button(this).apply {
            text = "Server settings"
            setOnClickListener { showServerSettings() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(syncRow, matchWrap())

        progress = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        root.addView(progress, matchWrap())

        statusText = TextView(this).apply {
            textSize = 16f
            visibility = View.GONE
        }
        root.addView(statusText, matchWrap().apply { topMargin = dp(4) })

        // The meal from the link
        resultSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        mealNameText = TextView(this).apply {
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
        }
        resultSection.addView(mealNameText, matchWrap().apply { topMargin = dp(12) })

        mealTypeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                mealTypes.map { it.first },
            )
        }
        resultSection.addView(mealTypeSpinner, matchWrap())

        resultSection.addView(TextView(this).apply {
            text = "Change the grams if they look wrong, then tap Save again. Set 0 to remove a food."
            textSize = 13f
            alpha = 0.7f
        })
        itemsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        resultSection.addView(itemsBox, matchWrap())

        totalsText = TextView(this).apply {
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
        }
        resultSection.addView(totalsText, matchWrap().apply { topMargin = dp(8) })

        saveButton = Button(this).apply {
            text = "Save to Samsung Health"
            setOnClickListener { save() }
        }
        resultSection.addView(saveButton, matchWrap().apply { topMargin = dp(8) })

        openShealthButton = Button(this).apply {
            text = "Open Samsung Health"
            visibility = View.GONE
            setOnClickListener { openSamsungHealth() }
        }
        resultSection.addView(openShealthButton, matchWrap())
        root.addView(resultSection, matchWrap())

        // How to use, and setup
        root.addView(TextView(this).apply {
            text = "For AI apps without MCP: links"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
        }, matchWrap().apply { topMargin = dp(28) })
        root.addView(TextView(this).apply {
            textSize = 15f
            text = "1. Copy the instruction below and save it once in your AI app " +
                "(Gemini: a Gem or Saved info. ChatGPT: a project or custom instructions. " +
                "Claude: a project or your preferences. Muse: send it once and ask it to remember).\n" +
                "2. Send the AI app a photo and a voice or text note of your meal.\n" +
                "3. Tap \"Log this meal\" at the end of its answer. This app opens and saves it to Samsung Health."
        }, matchWrap().apply { topMargin = dp(4) })

        root.addView(Button(this).apply {
            text = "Copy instruction for AI apps"
            setOnClickListener { copyInstruction() }
        }, matchWrap().apply { topMargin = dp(8) })

        root.addView(Button(this).apply {
            text = "Try a sample meal (not saved)"
            setOnClickListener { openLink(MealLink.SAMPLE_LINK, autoSave = false) }
        }, matchWrap())

        root.addView(Button(this).apply {
            text = "Let links open this app"
            setOnClickListener { openLinkSettings() }
        }, matchWrap())

        root.addView(Switch(this).apply {
            text = "Save automatically when I tap a link"
            isChecked = prefs.getBoolean(KEY_AUTOSAVE, true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(KEY_AUTOSAVE, checked).apply()
            }
            setPadding(0, dp(12), 0, dp(8))
        }, matchWrap())

        return ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
    }

    private fun showResult(result: MealResult, id: String) {
        meal = result
        batchId = id
        mealTime = Instant.now()
        mealNameText.text = result.mealName
        val typeIndex = mealTypes.indexOfFirst { it.second == result.mealType }
        mealTypeSpinner.setSelection(if (typeIndex >= 0) typeIndex else defaultMealTypeIndex())
        itemsBox.removeAllViews()
        result.items.forEach { addItemRow(it) }
        updateTotals()
        resultSection.visibility = View.VISIBLE
        openShealthButton.visibility = View.GONE
    }

    private fun addItemRow(item: FoodItem) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(TextView(this).apply {
            text = item.name
            textSize = 16f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val gramsInput = EditText(this).apply {
            setText(formatNumber(item.grams))
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            gravity = Gravity.END
            setSelectAllOnFocus(true)
        }
        top.addView(gramsInput, LinearLayout.LayoutParams(dp(72), ViewGroup.LayoutParams.WRAP_CONTENT))
        top.addView(TextView(this).apply { text = " g" })

        val kcalText = TextView(this).apply {
            gravity = Gravity.END
            textSize = 16f
        }
        top.addView(kcalText, LinearLayout.LayoutParams(dp(84), ViewGroup.LayoutParams.WRAP_CONTENT))

        val detailText = TextView(this).apply {
            textSize = 13f
            alpha = 0.75f
        }
        row.addView(top)
        row.addView(detailText)

        fun refresh() {
            kcalText.text = "${item.kcal.roundToInt()} kcal"
            detailText.text = "Protein ${one(item.protein)} g · Carbs ${one(item.carbs)} g · " +
                "Fat ${one(item.fat)} g · Fiber ${one(item.fiber)} g"
        }
        refresh()

        gramsInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                item.grams = s?.toString()?.replace(',', '.')?.toDoubleOrNull() ?: 0.0
                refresh()
                updateTotals()
            }
        })
        itemsBox.addView(row, matchWrap())
    }

    private fun updateTotals() {
        val items = meal?.items.orEmpty().filter { it.grams > 0.0 }
        totalsText.text = "Total: ${items.sumOf { it.kcal }.roundToInt()} kcal · " +
            "Protein ${one(items.sumOf { it.protein })} g · " +
            "Carbs ${one(items.sumOf { it.carbs })} g · " +
            "Fat ${one(items.sumOf { it.fat })} g · " +
            "Fiber ${one(items.sumOf { it.fiber })} g"
    }

    // ---- Saving ----

    private fun save() {
        val current = meal ?: return
        when (HealthConnectClient.getSdkStatus(this)) {
            HealthConnectClient.SDK_AVAILABLE -> Unit
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> {
                setStatus("Please update Health Connect first, then try again.")
                return
            }
            else -> {
                setStatus("Health Connect is not available on this phone.")
                return
            }
        }

        val client = HealthConnectClient.getOrCreate(this)
        lifecycleScope.launch {
            val allowed = try {
                HealthWriter.hasPermission(client)
            } catch (e: Exception) {
                false
            }
            if (!allowed) {
                // After you answer, the permission callback calls save() again.
                requestHealthPermission.launch(HealthWriter.PERMISSIONS)
                return@launch
            }
            setBusy(true)
            try {
                val count = HealthWriter.write(client, current, selectedMealType(), mealTime, batchId)
                val kcal = current.items.filter { it.grams > 0.0 }.sumOf { it.kcal }.roundToInt()
                setStatus("Saved $count foods ($kcal kcal). Samsung Health shows them after it syncs.")
                openShealthButton.visibility = View.VISIBLE
            } catch (e: Exception) {
                setStatus("Could not save: ${e.message}")
            } finally {
                setBusy(false)
            }
        }
    }

    // ---- Small actions ----

    private fun copyInstruction() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("Meal Log instruction", MealLink.INSTRUCTION))
        toast("Copied. Paste it into your AI app.")
    }

    private fun openLinkSettings() {
        val intent = if (Build.VERSION.SDK_INT >= 31) {
            Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, Uri.parse("package:$packageName"))
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun openSamsungHealth() {
        val intent = packageManager.getLaunchIntentForPackage(SAMSUNG_HEALTH_PACKAGE)
        if (intent != null) startActivity(intent) else toast("Samsung Health is not installed.")
    }

    // ---- Helpers ----

    private fun selectedMealType(): Int =
        mealTypes.getOrNull(mealTypeSpinner.selectedItemPosition)?.third ?: MealType.MEAL_TYPE_UNKNOWN

    private fun defaultMealTypeIndex(): Int {
        val hour = LocalTime.now().hour
        return when {
            hour < 11 -> 0 // breakfast
            hour < 15 -> 1 // lunch
            hour in 17..21 -> 2 // dinner
            else -> 3 // snack
        }
    }

    private fun setBusy(busy: Boolean) {
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        saveButton.isEnabled = !busy
    }

    private fun setStatus(message: String) {
        statusText.text = message
        statusText.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun matchWrap() =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun one(value: Double): String = String.format(Locale.US, "%.1f", value)

    private fun formatNumber(value: Double): String =
        if (value == Math.floor(value)) value.toLong().toString() else one(value)

    companion object {
        private const val KEY_AUTOSAVE = "auto_save"
        private const val SAMSUNG_HEALTH_PACKAGE = "com.sec.android.app.shealth"
    }
}
