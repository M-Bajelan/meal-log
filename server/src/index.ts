/**
 * Meal Log MCP server (Cloudflare Worker).
 *
 * AI app (Claude, ...) --MCP: log_meal--> this Worker --> D1 "meals" queue
 * Meal Log Android app --GET /api/meals--> takes the meals --> Health Connect --> Samsung Health
 * Meal Log Android app --POST /api/meals/ack--> meals are deleted from the queue
 *
 * Routes:
 *   POST /mcp/<mcp_token>     MCP endpoint (stateless, Streamable HTTP), secret in the path
 *   POST /mcp                 same, with "Authorization: Bearer <mcp_token>"
 *   GET  /api/meals           pending meals for the phone   (Authorization: Bearer <app_token>)
 *   POST /api/meals/ack       {"ids": [...]} delete meals the phone has saved
 *   GET  /                    health check
 *
 * Both tokens live in the D1 table "config", so no Worker secrets are needed.
 */
import { McpServer } from "@modelcontextprotocol/server";
import { createMcpHandler } from "agents/mcp/server";
import { z } from "zod";

export interface Env {
  DB: D1Database;
}

const MEAL_TYPES = ["breakfast", "lunch", "dinner", "snack"] as const;

const LOG_MEAL_DESCRIPTION = `Save a meal the user ate to their Samsung Health food log (through their Meal Log phone app).

Use this when the user sends a meal: a photo, a voice note or text. Before calling:
1. List every food as its own item, including cooking oil, butter, sauces and drinks.
   The user's note is the most reliable source: if they give a weight, use it.
2. Estimate grams as eaten (cooked weight). Size cues: a dinner plate is about 26 cm, a fork about 19 cm.
3. For each item, calculate kcal, protein, carbs, fat, saturated fat, sugar, fiber (grams) and
   sodium (mg) from standard food data (USDA or the Dutch NEVO table). kcal should match the macros
   (about 4 kcal per gram of protein or carbs, 9 per gram of fat).
4. Show the user a short table of the items and the total, then call this tool.
If something is unclear, use your single best estimate. Do not ask follow-up questions unless the meal is impossible to identify.`;

const itemSchema = z.object({
  name: z.string().min(1).max(120).describe("Short English name with cooking method, e.g. 'Chicken thigh, grilled'"),
  grams: z.number().min(0).max(5000),
  kcal: z.number().min(0).max(10000),
  protein_g: z.number().min(0).max(1000),
  carbs_g: z.number().min(0).max(1000),
  fat_g: z.number().min(0).max(1000),
  saturated_fat_g: z.number().min(0).max(1000),
  sugar_g: z.number().min(0).max(1000),
  fiber_g: z.number().min(0).max(1000),
  sodium_mg: z.number().min(0).max(100000),
});

type Item = z.infer<typeof itemSchema>;

function text(t: string) {
  return { content: [{ type: "text" as const, text: t }] };
}

function createServer(env: Env) {
  const server = new McpServer({ name: "Meal Log", version: "1.0.0" });

  server.registerTool(
    "log_meal",
    {
      description: LOG_MEAL_DESCRIPTION,
      inputSchema: {
        meal_name: z.string().min(1).max(120).describe("Short name for the whole meal"),
        meal_type: z.enum(MEAL_TYPES).optional().describe("Leave out to let the phone pick by time of day"),
        eaten_at: z
          .string()
          .optional()
          .describe("When it was eaten, ISO 8601 with time zone. Leave out for 'now'."),
        items: z.array(itemSchema).min(1).max(50),
      },
    },
    async ({ meal_name, meal_type, eaten_at, items }) => {
      const id = crypto.randomUUID();
      const now = new Date();
      const parsed = eaten_at ? new Date(eaten_at) : now;
      const eatenAt = isNaN(parsed.getTime()) ? now : parsed;

      await env.DB.prepare(
        "INSERT INTO meals (id, created_at, eaten_at, meal_name, meal_type, items_json) VALUES (?, ?, ?, ?, ?, ?)",
      )
        .bind(id, now.toISOString(), eatenAt.toISOString(), meal_name, meal_type ?? null, JSON.stringify(items))
        .run();

      const kcal = Math.round(items.reduce((sum: number, i: Item) => sum + i.kcal, 0));
      return text(
        `Queued "${meal_name}" (${items.length} foods, ${kcal} kcal, id ${id}). ` +
          `The Meal Log app saves it to Samsung Health the next time it syncs (when opened, or within about 15 minutes).`,
      );
    },
  );

  server.registerTool(
    "list_pending_meals",
    {
      description:
        "List meals that were logged but not yet picked up by the Meal Log phone app. Use it to check or undo a meal.",
    },
    async () => {
      const { results } = await env.DB.prepare(
        "SELECT id, eaten_at, meal_name, meal_type, items_json FROM meals ORDER BY created_at",
      ).all<{ id: string; eaten_at: string; meal_name: string; meal_type: string | null; items_json: string }>();
      if (!results.length) return text("No pending meals. Everything has reached the phone.");
      const lines = results.map((r) => {
        const items = JSON.parse(r.items_json) as Item[];
        const kcal = Math.round(items.reduce((s, i) => s + i.kcal, 0));
        return `- ${r.id}: ${r.meal_name} (${r.meal_type ?? "auto"}), ${kcal} kcal, eaten ${r.eaten_at}`;
      });
      return text(lines.join("\n"));
    },
  );

  server.registerTool(
    "delete_pending_meal",
    {
      description:
        "Delete a meal that is still pending (not yet saved by the phone). Meals already in Samsung Health must be deleted there.",
      inputSchema: { id: z.string().min(1) },
    },
    async ({ id }) => {
      const res = await env.DB.prepare("DELETE FROM meals WHERE id = ?").bind(id).run();
      return text(res.meta.changes ? `Deleted pending meal ${id}.` : `No pending meal with id ${id}. It may already be on the phone.`);
    },
  );

  return server;
}

// ---- Tokens ----

let tokenCache: { mcp: string; app: string } | null = null;

async function tokens(env: Env) {
  if (tokenCache) return tokenCache;
  const { results } = await env.DB.prepare("SELECT key, value FROM config WHERE key IN ('mcp_token', 'app_token')").all<{
    key: string;
    value: string;
  }>();
  const map = Object.fromEntries(results.map((r) => [r.key, r.value]));
  if (!map.mcp_token || !map.app_token) throw new Error("Tokens are missing in the config table");
  tokenCache = { mcp: map.mcp_token, app: map.app_token };
  return tokenCache;
}

function sameText(a: string, b: string): boolean {
  const x = new TextEncoder().encode(a);
  const y = new TextEncoder().encode(b);
  if (x.byteLength !== y.byteLength) return false;
  return crypto.subtle.timingSafeEqual(x, y);
}

function json(data: unknown, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" },
  });
}

// ---- Phone API ----

async function handleApi(request: Request, env: Env, path: string): Promise<Response> {
  const auth = request.headers.get("authorization") ?? "";
  const given = auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
  if (!given || !sameText(given, (await tokens(env)).app)) return json({ error: "unauthorized" }, 401);

  if (path === "/api/meals" && request.method === "GET") {
    const { results } = await env.DB.prepare(
      "SELECT id, created_at, eaten_at, meal_name, meal_type, items_json FROM meals ORDER BY created_at LIMIT 100",
    ).all<{ id: string; created_at: string; eaten_at: string; meal_name: string; meal_type: string | null; items_json: string }>();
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
    if (ids.length) {
      await env.DB.batch(ids.map((id) => env.DB.prepare("DELETE FROM meals WHERE id = ?").bind(id)));
    }
    return json({ deleted: ids.length });
  }

  return json({ error: "not found" }, 404);
}

// ---- MCP ----

/** Hands the request to the stateless MCP handler on the fixed route /mcp, without the token in the path. */
function serveMcp(request: Request, url: URL, env: Env, ctx: ExecutionContext): Promise<Response> {
  const inner = new Request(new URL("/mcp" + url.search, url.origin), request);
  return createMcpHandler(() => createServer(env), { route: "/mcp" })(inner, env, ctx);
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
      if (!sameText(decodeURIComponent(match[1]), (await tokens(env)).mcp)) {
        return new Response("Not found", { status: 404 });
      }
      return serveMcp(request, url, env, ctx);
    }

    // Option B: plain /mcp with "Authorization: Bearer <mcp_token>" (Claude Code, Cursor, other clients).
    if (path === "/mcp") {
      const auth = request.headers.get("authorization") ?? "";
      const given = auth.toLowerCase().startsWith("bearer ") ? auth.slice(7).trim() : "";
      if (!given || !sameText(given, (await tokens(env)).mcp)) {
        return json({ error: "unauthorized", hint: "Send Authorization: Bearer <token>" }, 401);
      }
      return serveMcp(request, url, env, ctx);
    }

    return new Response("Not found", { status: 404 });
  },
} satisfies ExportedHandler<Env>;
