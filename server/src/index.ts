/**
 * Meal Log MCP server (Cloudflare Worker).
 *
 * AI app (Claude, Muse, ...) --MCP: log_meal--> this Worker --> D1 "meals" table
 * Meal Log Android app --GET /api/meals--> takes pending meals --> Health Connect --> Samsung Health
 * Meal Log Android app --POST /api/meals/ack--> meals are marked delivered (kept 30 days as history)
 *
 * Routes:
 *   POST /mcp/<mcp_token>     MCP endpoint (stateless, Streamable HTTP), secret in the path
 *   POST /mcp                 same, with "Authorization: Bearer <mcp_token>"
 *   GET  /api/meals           pending meals for the phone   (Authorization: Bearer <app_token>)
 *   POST /api/meals/ack       {"ids": [...]} mark meals the phone has saved
 *   GET  /                    health check
 *
 * Tokens and the time zone live in the D1 table "config", so no Worker secrets are needed.
 * Every tool call and phone sync writes one JSON log line (Cloudflare Workers Logs).
 */
import { McpServer } from "@modelcontextprotocol/server";
import { createMcpHandler } from "agents/mcp/server";
import { z } from "zod";

export interface Env {
  DB: D1Database;
}

const MEAL_TYPES = ["breakfast", "lunch", "dinner", "snack"];
const HISTORY_DAYS = 30;
const MAX_PAST_DAYS = 7;

const LOG_MEAL_DESCRIPTION = `Save a meal the user ate to their Samsung Health food log (through their Meal Log phone app).

Use this when the user sends a meal: a photo, a voice note or text. Before calling:
1. List every food as its own item, including cooking oil, butter, sauces and drinks.
   The user's note is the most reliable source: if they give a weight, use it.
2. Estimate grams as eaten (cooked weight). Size cues: a dinner plate is about 26 cm, a fork about 19 cm.
3. For each item, calculate kcal, protein, carbs, fat, saturated fat, sugar, fiber (grams) and
   sodium (mg) from standard food data (USDA or the Dutch NEVO table). kcal should match the macros
   (about 4 kcal per gram of protein or carbs, 9 per gram of fat).
4. Show the user a short table of the items and the total, then call this tool.
Numbers are plain numbers without units. Leave eaten_at out unless the user said the meal was at another time.
If something is unclear, use your single best estimate. Do not ask follow-up questions unless the meal is impossible to identify.
After calling, tell the user exactly what the tool answered.`;

// Lenient on purpose: AI apps sometimes send numbers as strings ("120 g"), capitalised
// meal types or extra fields. We clean the values in code instead of rejecting the call.
const num = z.union([z.number(), z.string()]);

const itemSchema = z
  .object({
    name: z.string().describe("Short English name with cooking method, e.g. 'Chicken thigh, grilled'"),
    grams: num,
    kcal: num,
    protein_g: num.optional(),
    carbs_g: num.optional(),
    fat_g: num.optional(),
    saturated_fat_g: num.optional(),
    sugar_g: num.optional(),
    fiber_g: num.optional(),
    sodium_mg: num.optional(),
  })
  .passthrough();

interface Item {
  name: string;
  grams: number;
  kcal: number;
  protein_g: number;
  carbs_g: number;
  fat_g: number;
  saturated_fat_g: number;
  sugar_g: number;
  fiber_g: number;
  sodium_mg: number;
}

interface Config {
  mcp: string;
  app: string;
  timezone: string;
}

// ---- Small helpers ----

function log(event: string, data: Record<string, unknown>) {
  console.log(JSON.stringify({ event, ...data }));
}

function text(t: string, isError = false) {
  return { content: [{ type: "text" as const, text: t }], ...(isError ? { isError: true } : {}) };
}

/** "120", "120 g", "1,5" -> number. Anything else -> 0. Clamped to 0..max. */
function toNumber(value: unknown, max: number): number {
  let n: number;
  if (typeof value === "number") n = value;
  else if (typeof value === "string") n = parseFloat(value.replace(",", ".").replace(/[^0-9.\-]/g, ""));
  else n = 0;
  if (!Number.isFinite(n) || n < 0) return 0;
  return Math.min(n, max);
}

function cleanItem(raw: z.infer<typeof itemSchema>): Item {
  return {
    name: String(raw.name).trim().slice(0, 120) || "Food",
    grams: toNumber(raw.grams, 5000),
    kcal: toNumber(raw.kcal, 10000),
    protein_g: toNumber(raw.protein_g, 1000),
    carbs_g: toNumber(raw.carbs_g, 1000),
    fat_g: toNumber(raw.fat_g, 1000),
    saturated_fat_g: toNumber(raw.saturated_fat_g, 1000),
    sugar_g: toNumber(raw.sugar_g, 1000),
    fiber_g: toNumber(raw.fiber_g, 1000),
    sodium_mg: toNumber(raw.sodium_mg, 100000),
  };
}

function cleanMealType(value: unknown): string | null {
  const t = typeof value === "string" ? value.trim().toLowerCase() : "";
  if (MEAL_TYPES.includes(t)) return t;
  if (t.includes("snack") || t.includes("dessert")) return "snack";
  if (t.includes("breakfast") || t.includes("ontbijt")) return "breakfast";
  if (t.includes("lunch")) return "lunch";
  if (t.includes("dinner") || t.includes("supper") || t.includes("diner")) return "dinner";
  return null; // the phone picks by time of day
}

/** Offset in minutes of a time zone at a given moment, e.g. +60 for Amsterdam in winter. */
function zoneOffsetMinutes(timeZone: string, at: Date): number {
  const parts = new Intl.DateTimeFormat("en-US", {
    timeZone,
    hourCycle: "h23",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  }).formatToParts(at);
  const get = (type: string) => Number(parts.find((p) => p.type === type)?.value);
  const asUtc = Date.UTC(get("year"), get("month") - 1, get("day"), get("hour"), get("minute"), get("second"));
  return Math.round((asUtc - at.getTime()) / 60000);
}

function localTimeText(date: Date, timeZone: string): string {
  return new Intl.DateTimeFormat("en-GB", {
    timeZone,
    weekday: "short",
    day: "numeric",
    month: "short",
    hour: "2-digit",
    minute: "2-digit",
  }).format(date);
}

/**
 * Turns the AI's eaten_at into a safe time. AI apps often get the year or the time zone wrong,
 * which puts the meal on another day in Samsung Health, so:
 * - missing or unreadable -> now
 * - no time zone given    -> read it in the user's time zone
 * - in the future         -> now
 * - more than 7 days ago  -> now (almost always a wrong year)
 */
function cleanEatenAt(value: unknown, timeZone: string, now: Date): { at: Date; note: string | null } {
  if (typeof value !== "string" || !value.trim()) return { at: now, note: null };
  const raw = value.trim();
  const hasZone = /([zZ]|[+-]\d{2}:?\d{2})$/.test(raw);
  let at = new Date(raw);
  if (Number.isNaN(at.getTime())) return { at: now, note: `eaten_at "${raw}" was not a date; used now` };
  if (!hasZone) {
    // new Date() read it as UTC; shift it to the user's zone.
    at = new Date(at.getTime() - zoneOffsetMinutes(timeZone, at) * 60000);
  }
  if (at.getTime() > now.getTime() + 10 * 60000) return { at: now, note: `eaten_at "${raw}" was in the future; used now` };
  if (now.getTime() - at.getTime() > MAX_PAST_DAYS * 86400000) {
    return { at: now, note: `eaten_at "${raw}" was more than ${MAX_PAST_DAYS} days ago; used now` };
  }
  return { at, note: null };
}

// ---- Config (tokens, time zone) ----

let configCache: Config | null = null;

async function config(env: Env): Promise<Config> {
  if (configCache) return configCache;
  const { results } = await env.DB.prepare(
    "SELECT key, value FROM config WHERE key IN ('mcp_token', 'app_token', 'timezone')",
  ).all<{ key: string; value: string }>();
  const map = Object.fromEntries(results.map((r) => [r.key, r.value]));
  if (!map.mcp_token || !map.app_token) throw new Error("Tokens are missing in the config table");
  configCache = { mcp: map.mcp_token, app: map.app_token, timezone: map.timezone || "Europe/Amsterdam" };
  return configCache;
}

// ---- MCP tools ----

function createServer(env: Env, source: string) {
  const server = new McpServer({ name: "Meal Log", version: "1.1.0" });

  server.registerTool(
    "log_meal",
    {
      description: LOG_MEAL_DESCRIPTION,
      inputSchema: {
        meal_name: z.string().describe("Short name for the whole meal"),
        meal_type: z
          .string()
          .optional()
          .describe("breakfast, lunch, dinner or snack. Leave out to let the phone pick by time of day."),
        eaten_at: z
          .string()
          .optional()
          .describe("Only if the user said another time. ISO 8601, e.g. 2026-12-22T13:05:00+01:00. Leave out for now."),
        items: z.array(itemSchema).describe("Every food in the meal, one item each"),
      },
    },
    async (args) => {
      const now = new Date();
      try {
        const cfg = await config(env);
        const items = (args.items ?? []).map(cleanItem).filter((i) => i.grams > 0 || i.kcal > 0).slice(0, 50);
        if (!items.length) {
          log("log_meal_rejected", { source, reason: "no items with grams or kcal", args });
          return text("Nothing was saved: the meal had no foods with grams or kcal. Please list the foods and call log_meal again.", true);
        }
        const mealName = String(args.meal_name ?? "").trim().slice(0, 120) || "Meal";
        const mealType = cleanMealType(args.meal_type);
        const { at, note } = cleanEatenAt(args.eaten_at, cfg.timezone, now);
        const id = crypto.randomUUID();

        await env.DB.prepare(
          "INSERT INTO meals (id, created_at, eaten_at, meal_name, meal_type, items_json, source, note) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        )
          .bind(id, now.toISOString(), at.toISOString(), mealName, mealType, JSON.stringify(items), source, note)
          .run();

        const kcal = Math.round(items.reduce((s, i) => s + i.kcal, 0));
        log("log_meal_saved", {
          source,
          id,
          meal_name: mealName,
          meal_type: mealType ?? "auto",
          eaten_at: at.toISOString(),
          eaten_at_sent: args.eaten_at ?? null,
          items: items.length,
          kcal,
          note,
        });
        return text(
          `Saved "${mealName}" for ${localTimeText(at, cfg.timezone)} (${mealType ?? "meal type by time of day"}): ` +
            `${items.length} foods, ${kcal} kcal. It reaches Samsung Health when the Meal Log app syncs ` +
            `(when opened, or in the background within about 15 minutes).` +
            (note ? ` Note: ${note}.` : ""),
        );
      } catch (e) {
        log("log_meal_failed", { source, error: String(e), args });
        return text(`Nothing was saved because of a server error: ${String(e)}`, true);
      }
    },
  );

  server.registerTool(
    "list_recent_meals",
    {
      description:
        "List the last meals logged in the past 30 days, with their status: waiting for the phone, or delivered to the phone (and when). Use it to check whether a meal arrived.",
      inputSchema: { limit: z.number().optional().describe("How many, default 10, at most 50") },
    },
    async ({ limit }) => {
      const cfg = await config(env);
      const n = Math.min(Math.max(Math.round(limit ?? 10), 1), 50);
      const { results } = await env.DB.prepare(
        "SELECT id, eaten_at, meal_name, meal_type, items_json, delivered_at, source FROM meals ORDER BY created_at DESC LIMIT ?",
      )
        .bind(n)
        .all<{
          id: string;
          eaten_at: string;
          meal_name: string;
          meal_type: string | null;
          items_json: string;
          delivered_at: string | null;
          source: string | null;
        }>();
      log("list_recent_meals", { source, count: results.length });
      if (!results.length) return text("No meals logged in the past 30 days.");
      const lines = results.map((r) => {
        const items = JSON.parse(r.items_json) as Item[];
        const kcal = Math.round(items.reduce((s, i) => s + i.kcal, 0));
        const status = r.delivered_at
          ? `delivered to phone ${localTimeText(new Date(r.delivered_at), cfg.timezone)}`
          : "WAITING for the phone";
        return `- ${localTimeText(new Date(r.eaten_at), cfg.timezone)}: ${r.meal_name} (${r.meal_type ?? "auto"}), ${kcal} kcal: ${status} [id ${r.id}]`;
      });
      return text(lines.join("\n"));
    },
  );

  server.registerTool(
    "list_pending_meals",
    {
      description: "List meals that were logged but not yet picked up by the Meal Log phone app.",
    },
    async () => {
      const cfg = await config(env);
      const { results } = await env.DB.prepare(
        "SELECT id, eaten_at, meal_name, meal_type, items_json FROM meals WHERE delivered_at IS NULL ORDER BY created_at",
      ).all<{ id: string; eaten_at: string; meal_name: string; meal_type: string | null; items_json: string }>();
      log("list_pending_meals", { source, count: results.length });
      if (!results.length) return text("No pending meals. Everything has reached the phone.");
      const lines = results.map((r) => {
        const items = JSON.parse(r.items_json) as Item[];
        const kcal = Math.round(items.reduce((s, i) => s + i.kcal, 0));
        return `- ${r.id}: ${r.meal_name} (${r.meal_type ?? "auto"}), ${kcal} kcal, eaten ${localTimeText(new Date(r.eaten_at), cfg.timezone)}`;
      });
      return text(lines.join("\n"));
    },
  );

  server.registerTool(
    "delete_pending_meal",
    {
      description:
        "Delete a meal that is still waiting for the phone. Meals already delivered must be deleted in Samsung Health.",
      inputSchema: { id: z.string() },
    },
    async ({ id }) => {
      const res = await env.DB.prepare("DELETE FROM meals WHERE id = ? AND delivered_at IS NULL").bind(id).run();
      log("delete_pending_meal", { source, id, deleted: res.meta.changes });
      return text(
        res.meta.changes
          ? `Deleted pending meal ${id}.`
          : `No pending meal with id ${id}. It may already be on the phone; delete it in Samsung Health.`,
      );
    },
  );

  return server;
}

// ---- Auth helpers ----

function sameText(a: string, b: string): boolean {
  const x = new TextEncoder().encode(a);
  const y = new TextEncoder().encode(b);
  if (x.byteLength !== y.byteLength) return false;
  return crypto.subtle.timingSafeEqual(x, y);
}

function bearer(request: Request): string {
  const auth = request.headers.get("authorization") ?? "";
  return auth.toLowerCase().startsWith("bearer ") ? auth.slice(7).trim() : "";
}

function json(data: unknown, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" },
  });
}

// ---- Phone API ----

async function handleApi(request: Request, env: Env, path: string): Promise<Response> {
  const given = bearer(request);
  if (!given || !sameText(given, (await config(env)).app)) return json({ error: "unauthorized" }, 401);

  if (path === "/api/meals" && request.method === "GET") {
    const { results } = await env.DB.prepare(
      "SELECT id, created_at, eaten_at, meal_name, meal_type, items_json FROM meals WHERE delivered_at IS NULL ORDER BY created_at LIMIT 100",
    ).all<{ id: string; created_at: string; eaten_at: string; meal_name: string; meal_type: string | null; items_json: string }>();
    log("phone_pull", { pending: results.length });
    return json({
      meals: results.map((r) => ({
        id: r.id,
        created_at: r.created_at,
        eaten_at: r.eaten_at,
        meal_name: r.meal_name,
        meal_type: r.meal_type,
        items: JSON.parse(r.items_json),
      })),
    });
  }

  if (path === "/api/meals/ack" && request.method === "POST") {
    let ids: unknown;
    try {
      ids = ((await request.json()) as { ids?: unknown }).ids;
    } catch {
      return json({ error: "bad json" }, 400);
    }
    if (!Array.isArray(ids) || ids.length > 100 || !ids.every((i) => typeof i === "string")) {
      return json({ error: "ids must be a list of strings" }, 400);
    }
    const now = new Date().toISOString();
    const cutoff = new Date(Date.now() - HISTORY_DAYS * 86400000).toISOString();
    await env.DB.batch([
      ...ids.map((id) => env.DB.prepare("UPDATE meals SET delivered_at = ? WHERE id = ? AND delivered_at IS NULL").bind(now, id)),
      env.DB.prepare("DELETE FROM meals WHERE delivered_at IS NOT NULL AND delivered_at < ?").bind(cutoff),
    ]);
    log("phone_ack", { delivered: ids.length, ids });
    return json({ delivered: ids.length });
  }

  return json({ error: "not found" }, 404);
}

// ---- MCP ----

/** Hands the request to the stateless MCP handler on the fixed route /mcp, without the token in the path. */
function serveMcp(request: Request, url: URL, env: Env, ctx: ExecutionContext): Promise<Response> {
  const source = (request.headers.get("user-agent") ?? "unknown").slice(0, 80);
  const inner = new Request(new URL("/mcp" + url.search, url.origin), request);
  return createMcpHandler(() => createServer(env, source), { route: "/mcp" })(inner, env, ctx);
}

// ---- Entry ----

export default {
  async fetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    const url = new URL(request.url);
    const path = url.pathname.replace(/\/+$/, "") || "/";

    if (path === "/") return new Response("Meal Log MCP server is running.\n");

    if (path.startsWith("/api/")) return handleApi(request, env, path);

    // Option A: secret in the path, for clients without custom headers (Claude custom connectors).
    const match = path.match(/^\/mcp\/([^/]+)$/);
    if (match) {
      if (!sameText(decodeURIComponent(match[1]), (await config(env)).mcp)) {
        return new Response("Not found", { status: 404 });
      }
      return serveMcp(request, url, env, ctx);
    }

    // Option B: plain /mcp with "Authorization: Bearer <mcp_token>" (Muse, Claude Code, Cursor, ...).
    if (path === "/mcp") {
      const given = bearer(request);
      if (!given || !sameText(given, (await config(env)).mcp)) {
        return json({ error: "unauthorized", hint: "Send Authorization: Bearer <token>" }, 401);
      }
      return serveMcp(request, url, env, ctx);
    }

    return new Response("Not found", { status: 404 });
  },
} satisfies ExportedHandler<Env>;
