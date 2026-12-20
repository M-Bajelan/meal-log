package com.mo.meallog

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.util.Linkify
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.records.MealType
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.LocalTime
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private lateinit var prefs: SharedPreferences

    // State of the current meal
    private var imageBytes: ByteArray? = null
    private var meal: MealResult? = null
    private var mealTime: Instant = Instant.now()
    private var batchId: String = UUID.randomUUID().toString()

    /** True while quick mode runs: photo -> voice -> analyze -> save, with no taps in between. */
    private var quickFlowActive = false

    // Views
    private lateinit var preview: ImageView
    private lateinit var noteInput: EditText
    private lateinit var mealTypeSpinner: Spinner
    private lateinit var photoButton: Button
    private lateinit var galleryButton: Button
    private lateinit var speakButton: Button
    private lateinit var analyzeButton: Button
    private lateinit var saveButton: Button
    private lateinit var openShealthButton: Button
    private lateinit var progress: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var resultSection: LinearLayout
    private lateinit var mealNameText: TextView
    private lateinit var itemsBox: LinearLayout
    private lateinit var totalsText: TextView
    private lateinit var aiNoteText: TextView

    private val mealTypes = listOf(
        "Breakfast" to MealType.MEAL_TYPE_BREAKFAST,
        "Lunch" to MealType.MEAL_TYPE_LUNCH,
        "Dinner" to MealType.MEAL_TYPE_DINNER,
        "Snack" to MealType.MEAL_TYPE_SNACK,
    )

    // ---- Results from other screens (camera, gallery, voice, Health Connect) ----

    private val takePicture = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) onImageChosen(photoFileUri()) else stopQuickFlow()
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) onImageChosen(uri)
    }

    private val speak = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val text = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (res.resultCode == RESULT_OK && !text.isNullOrBlank()) appendNote(text)
        if (quickFlowActive) analyze()
    }

    private val requestHealthPermission =
        registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
            if (granted.containsAll(HealthWriter.PERMISSIONS)) {
                save()
            } else {
                stopQuickFlow()
                setStatus("Health Connect permission was not given, so nothing was saved.")
            }
        }

    // ---- Lifecycle ----

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("settings", MODE_PRIVATE)
        setContentView(buildUi())
        mealTypeSpinner.setSelection(defaultMealTypeIndex())

        if (savedInstanceState != null) {
            quickFlowActive = savedInstanceState.getBoolean(STATE_QUICK, false)
        } else if (apiKey().isBlank()) {
            showSettings()
        } else if (prefs.getBoolean(KEY_QUICK, false)) {
            startQuickFlow()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_QUICK, quickFlowActive)
    }

    // ---- UI ----

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(32))
        }

        val photoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        photoButton = Button(this).apply {
            text = "Take photo"
            setOnClickListener { takePhoto() }
        }
        galleryButton = Button(this).apply {
            text = "From gallery"
            setOnClickListener {
                pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        }
        photoRow.addView(photoButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        photoRow.addView(galleryButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(photoRow)

        preview = ImageView(this).apply {
            adjustViewBounds = true
            maxHeight = dp(280)
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        root.addView(preview, matchWrap().apply { topMargin = dp(8) })

        noteInput = EditText(this).apply {
            hint = "Optional: what is in it, how much, how it was cooked. " +
                "Example: 200 g rice, chicken thigh, 1 tbsp olive oil"
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 2
            gravity = Gravity.TOP or Gravity.START
        }
        root.addView(noteInput, matchWrap().apply { topMargin = dp(12) })

        val noteRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        speakButton = Button(this).apply {
            text = "Speak"
            setOnClickListener { startVoice() }
        }
        mealTypeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                mealTypes.map { it.first },
            )
        }
        noteRow.addView(speakButton)
        noteRow.addView(mealTypeSpinner, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(noteRow)

        analyzeButton = Button(this).apply {
            text = "Analyze meal"
            setOnClickListener { analyze() }
        }
        root.addView(analyzeButton, matchWrap().apply { topMargin = dp(8) })

        progress = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        root.addView(progress, matchWrap())

        statusText = TextView(this).apply { textSize = 15f }
        root.addView(statusText, matchWrap().apply { topMargin = dp(8) })

        // Result section
        resultSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        mealNameText = TextView(this).apply {
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
        }
        resultSection.addView(mealNameText, matchWrap().apply { topMargin = dp(12) })
        resultSection.addView(TextView(this).apply {
            text = "Change the grams if they look wrong. Set 0 to remove a food."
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
        aiNoteText = TextView(this).apply {
            textSize = 13f
            alpha = 0.7f
        }
        resultSection.addView(aiNoteText, matchWrap().apply { topMargin = dp(4) })
        saveButton = Button(this).apply {
            text = "Save to Samsung Health"
            setOnClickListener { save() }
        }
        resultSection.addView(saveButton, matchWrap().apply { topMargin = dp(8) })
        root.addView(resultSection, matchWrap())

        openShealthButton = Button(this).apply {
            text = "Open Samsung Health"
            visibility = View.GONE
            setOnClickListener { openSamsungHealth() }
        }
        root.addView(openShealthButton, matchWrap())

        val bottomRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bottomRow.addView(Button(this).apply {
            text = "New meal"
            setOnClickListener { resetMeal() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bottomRow.addView(Button(this).apply {
            text = "Settings"
            setOnClickListener { showSettings() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(bottomRow, matchWrap().apply { topMargin = dp(24) })

        return ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
    }

    private fun showResult(result: MealResult) {
        meal = result
        mealTime = Instant.now()
        batchId = UUID.randomUUID().toString()
        mealNameText.text = result.mealName
        itemsBox.removeAllViews()
        result.items.forEach { addItemRow(it) }
        aiNoteText.text = result.notes
        aiNoteText.visibility = if (result.notes.isBlank()) View.GONE else View.VISIBLE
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
            val guess = if (item.confidence == "low") " · rough guess" else ""
            detailText.text = "Protein ${one(item.protein)} g · Carbs ${one(item.carbs)} g · " +
                "Fat ${one(item.fat)} g · Fiber ${one(item.fiber)} g$guess"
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
        val kcal = items.sumOf { it.kcal }
        totalsText.text = "Total: ${kcal.roundToInt()} kcal · " +
            "Protein ${one(items.sumOf { it.protein })} g · " +
            "Carbs ${one(items.sumOf { it.carbs })} g · " +
            "Fat ${one(items.sumOf { it.fat })} g · " +
            "Fiber ${one(items.sumOf { it.fiber })} g"
    }

    // ---- Actions ----

    private fun startQuickFlow() {
        resetMeal()
        quickFlowActive = true
        takePhoto()
    }

    private fun stopQuickFlow() {
        quickFlowActive = false
    }

    private fun takePhoto() {
        try {
            takePicture.launch(photoFileUri())
        } catch (e: ActivityNotFoundException) {
            stopQuickFlow()
            toast("No camera app found.")
        }
    }

    private fun photoFileUri(): Uri {
        val dir = File(cacheDir, "images").apply { mkdirs() }
        return FileProvider.getUriForFile(this, "$packageName.fileprovider", File(dir, "meal.jpg"))
    }

    private fun onImageChosen(uri: Uri) {
        lifecycleScope.launch {
            try {
                val (bitmap, bytes) = withContext(Dispatchers.IO) { loadImage(uri) }
                imageBytes = bytes
                preview.setImageBitmap(bitmap)
                preview.visibility = View.VISIBLE
                clearResult()
                setStatus("")
                if (quickFlowActive) startVoice()
            } catch (e: Exception) {
                stopQuickFlow()
                setStatus("Could not read the photo: ${e.message}")
            }
        }
    }

    /** Loads the photo upright and makes it smaller, so the upload is fast. */
    private fun loadImage(uri: Uri): Pair<Bitmap, ByteArray> {
        val source = ImageDecoder.createSource(contentResolver, uri)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val scale = minOf(1.0, MAX_IMAGE_SIDE / maxOf(w, h).toDouble())
            decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
        return bitmap to out.toByteArray()
    }

    private fun startVoice() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "What is in it, how much, how was it cooked?")
        }
        try {
            speak.launch(intent)
        } catch (e: ActivityNotFoundException) {
            toast("No voice input app found. Use the mic on your keyboard instead.")
            if (quickFlowActive) analyze()
        }
    }

    private fun appendNote(text: String) {
        val current = noteInput.text.toString().trim()
        noteInput.setText(if (current.isEmpty()) text else "$current. $text")
        noteInput.setSelection(noteInput.text.length)
    }

    private fun analyze() {
        val key = apiKey()
        if (key.isBlank()) {
            stopQuickFlow()
            showSettings()
            return
        }
        val note = noteInput.text.toString().trim()
        val image = imageBytes
        if (image == null && note.isEmpty()) {
            stopQuickFlow()
            toast("Take a photo or write what you ate.")
            return
        }

        setBusy(true, "Analyzing your meal…")
        lifecycleScope.launch {
            val result = try {
                GeminiClient(key, model()).analyze(image, note)
            } catch (e: Exception) {
                stopQuickFlow()
                setBusy(false, "Could not analyze: ${e.message}")
                return@launch
            }
            setBusy(false, "")
            showResult(result)
            if (quickFlowActive) save()
        }
    }

    private fun save() {
        val current = meal ?: return
        when (HealthConnectClient.getSdkStatus(this)) {
            HealthConnectClient.SDK_AVAILABLE -> Unit
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> {
                stopQuickFlow()
                setStatus("Please update Health Connect first, then try again.")
                return
            }
            else -> {
                stopQuickFlow()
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
            try {
                setBusy(true, "Saving…")
                val count = HealthWriter.write(client, current, selectedMealType(), mealTime, batchId)
                val kcal = current.items.filter { it.grams > 0.0 }.sumOf { it.kcal }.roundToInt()
                setBusy(false, "Saved $count foods ($kcal kcal). Samsung Health shows them after it syncs with Health Connect.")
                openShealthButton.visibility = View.VISIBLE
                if (quickFlowActive) toast("Saved: ${current.mealName}, $kcal kcal")
            } catch (e: Exception) {
                setBusy(false, "Could not save: ${e.message}")
            } finally {
                stopQuickFlow()
            }
        }
    }

    private fun openSamsungHealth() {
        val intent = packageManager.getLaunchIntentForPackage(SAMSUNG_HEALTH_PACKAGE)
        if (intent != null) startActivity(intent) else toast("Samsung Health is not installed.")
    }

    private fun resetMeal() {
        imageBytes = null
        preview.setImageDrawable(null)
        preview.visibility = View.GONE
        noteInput.setText("")
        mealTypeSpinner.setSelection(defaultMealTypeIndex())
        clearResult()
        setStatus("")
    }

    private fun clearResult() {
        meal = null
        itemsBox.removeAllViews()
        resultSection.visibility = View.GONE
        openShealthButton.visibility = View.GONE
    }

    // ---- Settings ----

    private fun showSettings() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        box.addView(TextView(this).apply {
            autoLinkMask = Linkify.WEB_URLS
            linksClickable = true
            text = "Gemini API key. Get a free one at https://aistudio.google.com/apikey"
        })
        val keyInput = EditText(this).apply {
            setText(apiKey())
            hint = "Paste your API key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine(true)
        }
        box.addView(keyInput)
        box.addView(TextView(this).apply {
            text = "Model"
            setPadding(0, dp(12), 0, 0)
        })
        val modelInput = EditText(this).apply {
            setText(model())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine(true)
        }
        box.addView(modelInput)
        val quickSwitch = Switch(this).apply {
            text = "Quick mode: open the camera when the app starts, then ask for a voice note, " +
                "then analyze and save without asking."
            isChecked = prefs.getBoolean(KEY_QUICK, false)
            setPadding(0, dp(12), 0, dp(8))
        }
        box.addView(quickSwitch)

        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                prefs.edit()
                    .putString(KEY_API, keyInput.text.toString().trim())
                    .putString(KEY_MODEL, modelInput.text.toString().trim().ifBlank { DEFAULT_MODEL })
                    .putBoolean(KEY_QUICK, quickSwitch.isChecked)
                    .apply()
                toast("Settings saved")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- Helpers ----

    private fun apiKey(): String = prefs.getString(KEY_API, "").orEmpty()
    private fun model(): String = prefs.getString(KEY_MODEL, DEFAULT_MODEL).orEmpty().ifBlank { DEFAULT_MODEL }

    private fun selectedMealType(): Int =
        mealTypes.getOrNull(mealTypeSpinner.selectedItemPosition)?.second ?: MealType.MEAL_TYPE_UNKNOWN

    private fun defaultMealTypeIndex(): Int {
        val hour = LocalTime.now().hour
        return when {
            hour < 11 -> 0 // breakfast
            hour < 15 -> 1 // lunch
            hour in 17..21 -> 2 // dinner
            else -> 3 // snack
        }
    }

    private fun setBusy(busy: Boolean, message: String?) {
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        listOf(photoButton, galleryButton, speakButton, analyzeButton, saveButton).forEach { it.isEnabled = !busy }
        if (message != null) setStatus(message)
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
        private const val KEY_API = "api_key"
        private const val KEY_MODEL = "model"
        private const val KEY_QUICK = "quick_mode"
        private const val STATE_QUICK = "quick_flow_active"
        private const val DEFAULT_MODEL = "gemini-3.5-flash"
        private const val MAX_IMAGE_SIDE = 1536
        private const val SAMSUNG_HEALTH_PACKAGE = "com.sec.android.app.shealth"
    }
}
