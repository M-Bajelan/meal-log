-- Meals wait here until the phone app takes them, then they are deleted.
CREATE TABLE IF NOT EXISTS meals (
  id TEXT PRIMARY KEY,
  created_at TEXT NOT NULL,
  eaten_at TEXT NOT NULL,
  meal_name TEXT NOT NULL,
  meal_type TEXT,
  items_json TEXT NOT NULL
);

-- Holds 'mcp_token' (in the MCP URL) and 'app_token' (used by the phone app).
CREATE TABLE IF NOT EXISTS config (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
