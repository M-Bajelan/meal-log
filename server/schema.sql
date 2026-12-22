-- Meals wait here until the phone app takes them (delivered_at IS NULL).
-- delivered_at is set when the phone has saved the meal; delivered rows are kept 30 days as history.
CREATE TABLE IF NOT EXISTS meals (
  id TEXT PRIMARY KEY,
  created_at TEXT NOT NULL,
  eaten_at TEXT NOT NULL,
  meal_name TEXT NOT NULL,
  meal_type TEXT,
  items_json TEXT NOT NULL,
  delivered_at TEXT,
  source TEXT,
  note TEXT
);
CREATE INDEX IF NOT EXISTS meals_pending ON meals (delivered_at, created_at);

-- Holds 'mcp_token' (MCP), 'app_token' (phone app) and 'timezone' (e.g. Europe/Amsterdam).
CREATE TABLE IF NOT EXISTS config (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
