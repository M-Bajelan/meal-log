# Meal Log

A tiny private Android app that moves meals from AI chat apps into Samsung Health.

Two ways in:

```
1. MCP (automatic):  Claude --MCP log_meal--> Cloudflare Worker (server/) --> D1 queue --> Meal Log app (pulls every 15 min) --> Health Connect --> Samsung Health
2. Link (1 tap):     any AI app --"Log this meal" link--> Meal Log app --> Health Connect --> Samsung Health
```

## MCP server (`server/`)

- Cloudflare Worker, stateless MCP (`agents` `createMcpHandler`), tools: `log_meal`, `list_recent_meals`, `list_pending_meals`, `delete_pending_meal`.
- D1 database `meal-log`: table `meals` (pending until the phone saves a meal, then kept 30 days with `delivered_at` as history), table `config` (two tokens and `timezone`).
- `log_meal` is lenient: numbers as text, capitalised meal types and extra fields are cleaned, not rejected. `eaten_at` in the future, more than 7 days old, or unreadable becomes now; without a time zone it is read in `timezone`.
- Every tool call and phone sync writes one JSON log line (`log_meal_saved`, `log_meal_rejected`, `log_meal_failed`, `phone_pull`, `phone_ack`) to Cloudflare Workers Logs.
- MCP endpoint, two ways: `POST /mcp/<mcp_token>` (secret in the path, for Claude custom connectors) or `POST /mcp` with `Authorization: Bearer <mcp_token>` (Claude Code, Cursor and other clients with custom headers). Live at `https://meal-log-mcp.bajelandev.workers.dev`. Add `https://meal-log-mcp.bajelandev.workers.dev/mcp/<mcp_token>` as a custom connector in Claude.
- `GET /api/meals` and `POST /api/meals/ack` are for the phone (`Authorization: Bearer <app_token>`).
- Deploys with Cloudflare Workers Builds from this repo (root directory `server`).
- Local test: `cd server && npm i && npx wrangler d1 execute meal-log --local --file=schema.sql && npx wrangler dev`.
- Rotate a token: `UPDATE config SET value='<new>' WHERE key='mcp_token'` (then redeploy or wait for the Worker to restart).

## Link mode

```
AI app (Gemini / ChatGPT / Claude / Muse)  --"Log this meal" link-->  Meal Log  -->  Health Connect  -->  Samsung Health
```

- No API key, no server, no account. You use the AI apps you already have.
- The meal data lives only inside the link (after the `#`), so it never reaches a web server.

## How it works

1. You send a photo and a voice or text note to your AI app.
2. A saved instruction makes the AI end its answer with a **Log this meal** link.
3. You tap the link. Meal Log opens, shows the foods with grams, and saves them to Health Connect.
4. Samsung Health reads them from Health Connect.

Tapping the same link twice does not add the meal twice: each link gives fixed record ids.

## The link

```
https://m-bajelan.github.io/log/#meal=NAME&type=TYPE&items=ITEM;ITEM
ITEM = name,grams,kcal,protein,carbs,fat,saturated_fat,sugar,fiber,sodium_mg
```

The page at `m-bajelan.github.io` (repo `M-Bajelan.github.io`) holds two things:
- `.well-known/assetlinks.json` so Android opens these links straight in the app.
- `log/index.html`, a fallback that forwards the link to the app if it opens in a browser first.

## Setup

1. **Build and install:** every push to main builds the app and puts it at https://github.com/M-Bajelan/meal-log/releases/latest/download/meal-log.apk (open that on the phone). Locally:
   `gradle :app:assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`.
   The signing key is not in the repo. CI reads it from the `MEALLOG_KEYSTORE_B64` and `MEALLOG_KEYSTORE_PASSWORD` secrets, so every build has the same key and installs over the old one.
2. **AI apps:** open Meal Log, tap **Copy instruction for AI apps**, and save it once in each app:
   - Gemini: make a Gem, or add it to Saved info.
   - ChatGPT: a project's instructions, or Custom instructions.
   - Claude: a project's instructions, or your profile preferences.
   - Muse: send it once and ask it to remember.
3. **Samsung Health:** Settings > Health Connect > allow Samsung Health to **read Nutrition**.
4. The first time you save, allow **Nutrition** in the Health Connect window.
5. If a link opens the browser instead of the app: Meal Log > **Let links open this app** > turn on `m-bajelan.github.io`.

## Files

- `MealLink.kt` – reads the meal from the link, and the instruction text for the AI apps
- `MainActivity.kt` – the screen
- `HealthWriter.kt` – writes the foods to Health Connect
- `PermissionsRationaleActivity.kt` – the privacy screen Health Connect needs
