-- GameBox analytics schema (Cloudflare D1 / SQLite).
-- Apply with:
--   npx wrangler d1 execute gamebox-analytics --remote --file=schema.sql
-- (use --local for a local test database).

CREATE TABLE IF NOT EXISTS events (
  id              TEXT PRIMARY KEY,   -- event_id, or launch_id for game_end (dedupe key)
  name            TEXT NOT NULL,
  install_id      TEXT NOT NULL,
  session_id      TEXT,
  ts_client       INTEGER NOT NULL,
  ts_server       INTEGER NOT NULL,
  app_version     TEXT,
  version_code    INTEGER,
  api_level       INTEGER,
  device_class    TEXT,
  locale          TEXT,
  game_id         TEXT,
  category        TEXT,
  mode            TEXT,
  players         INTEGER,
  ai_support      TEXT,
  orientation     TEXT,
  source          TEXT,
  run_index       INTEGER,
  launch_id       TEXT,
  duration_ms     INTEGER,
  games_played    INTEGER,
  mode_views      INTEGER,
  game_count      INTEGER,
  end_reason      TEXT,
  from_cold_start INTEGER,
  schema_v        INTEGER,
  day             TEXT NOT NULL       -- UTC yyyy-MM-dd, derived from ts_client
);

CREATE INDEX IF NOT EXISTS idx_events_day_name ON events (day, name);
CREATE INDEX IF NOT EXISTS idx_events_ts_server ON events (ts_server);

CREATE TABLE IF NOT EXISTS installs (
  install_id TEXT PRIMARY KEY,        -- random UUID from the app; never a person
  first_day  TEXT NOT NULL,
  last_seen  INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_installs_first_day ON installs (first_day);

CREATE TABLE IF NOT EXISTS daily_install (
  day        TEXT NOT NULL,
  install_id TEXT NOT NULL,
  first_day  TEXT NOT NULL,
  PRIMARY KEY (day, install_id)
);

CREATE INDEX IF NOT EXISTS idx_daily_install_first ON daily_install (day, first_day);

CREATE TABLE IF NOT EXISTS metrics_daily (
  day        TEXT PRIMARY KEY,        -- yyyy-MM-dd (UTC)
  json       TEXT NOT NULL,           -- one small document per day
  updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS rate_limits (
  bucket       TEXT PRIMARY KEY,      -- e:<install>:<minute> / r:... / i:<ip>:...
  window_start INTEGER NOT NULL,
  count        INTEGER NOT NULL
);
