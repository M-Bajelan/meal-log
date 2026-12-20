# Meal Log

A small private Android app. You take a photo of your meal, add a voice or text note if you want,
and Gemini estimates each food with its grams and nutrients. You can fix the grams. Then the app
writes the meal to Health Connect, and Samsung Health reads it from there.

```
photo + note  ->  Gemini API  ->  foods, grams, nutrients  ->  Health Connect  ->  Samsung Health
```

## 1. Get a Gemini API key (free)

Go to https://aistudio.google.com/apikey and create a key.

## 2. Build the app on GitHub

1. Make a **private** GitHub repo and push this folder to it.
2. GitHub Actions builds the app on every push (tab **Actions** > **Build APK**).
3. When it is done, open the run and download **meal-log-apk** (a zip with the `.apk` file inside).

If the build fails, copy the error from the log.

## 3. Install it on your phone

1. Copy the `.apk` to your phone and open it.
2. If Samsung blocks it, turn off **Settings > Security and privacy > Auto Blocker** for the install,
   and allow your file app to install unknown apps. You can turn Auto Blocker on again after.
3. Updates: a new build installs over the old one and keeps your settings
   (the repo has a fixed signing key for this, so keep the repo private).

## 4. First use

1. Open **Meal Log**, paste your API key in Settings.
2. Take a photo, tap **Speak** or type a note (optional), tap **Analyze meal**.
3. Check the grams, change them if needed, tap **Save to Samsung Health**.
4. The first time, allow **Nutrition** in the Health Connect window.

## 5. Let Samsung Health read it (one time)

Samsung Health > menu > **Settings > Health Connect** > allow Samsung Health to **read Nutrition**.
Your meals then show in the Samsung Health food tracker after it syncs.

## Quick mode

Settings > **Quick mode**. Then opening the app does everything:
camera opens > you take the photo > voice note opens (speak or cancel) > it analyzes and saves.
No other taps.

## Tips for better estimates

- Say what the photo can't show: "fried in 1 tablespoon of butter", "250 grams of rice", "full-fat yogurt".
- Take the photo from about 45 degrees with the whole plate in view.
- A fork or spoon next to the plate helps with size.

## Files

- `MainActivity.kt` – the screen, camera, voice, flow
- `GeminiClient.kt` – the prompt and the call to Gemini
- `HealthWriter.kt` – writes the foods to Health Connect
- `PermissionsRationaleActivity.kt` – the privacy screen Health Connect needs
