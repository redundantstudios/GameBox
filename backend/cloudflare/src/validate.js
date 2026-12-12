/**
 * Pure event validation - no I/O, no bindings.
 *
 * Kept separate from index.js so it can be unit-tested with plain Node and so
 * the rules are readable in one place. The Worker rejects the whole batch when
 * any event is invalid, rather than storing a partial batch: a partially
 * accepted batch is the one case where a client retry could double-count.
 *
 * PRIVACY: nothing here accepts a name, email, phone, advertising id or device
 * identifier. install_id is a random UUID created by the app.
 */

export const SCHEMA_VERSION = 1;

export const EVENT_NAMES = new Set([
  "session_start",
  "session_end",
  "home_view",
  "mode_view",
  "game_start",
  "game_end",
]);

export const END_REASONS = new Set(["in_game_menu", "back", "unknown"]);
export const CATEGORIES = new Set(["1p", "2p", "3p", "4p", "5p", "party", "unknown"]);

export const MAX_BATCH = 50;
export const MAX_BODY_BYTES = 64 * 1024;
/**
 * How far an event's device clock may differ from the Worker's.
 *
 * Enforced PER EVENT, not per batch. Rejecting the whole batch meant one event
 * older than this permanently wedged a device's outbox: the client only drops
 * events after a 2xx, so every retry resent the same stale event and was
 * rejected again, and everything queued behind it never left the phone.
 */
export const MAX_CLOCK_SKEW_MS = 48 * 3600 * 1000;

/** Free-tier rate limits, per installation and per source IP. */
export const LIMITS = {
  eventsPerMinutePerInstall: 120,
  requestsPerMinutePerInstall: 12,
  requestsPerMinutePerIp: 60,
};

const MAX = {
  id: 64,
  installId: 64,
  gameId: 64,
  launchId: 64,
  sessionId: 64,
  appVersion: 32,
  mode: 32,
  deviceClass: 16,
  locale: 32,
  source: 32,
  aiSupport: 16,
  orientation: 16,
};

function str(value) {
  return typeof value === "string" ? value : "";
}

function isId(value, max = MAX.id) {
  return typeof value === "string" && value.length >= 8 && value.length <= max;
}

/**
 * A game id is NOT a UUID: it is the game's own folder/key name, and shipped
 * games include "chess", "ludo", "kiro" and "ember". The minimum is therefore
 * one character; the ceiling is still enforced. Everything else about the
 * check (a string, bounded length, no coercion) is unchanged, and it is a
 * separate function so event_id/install_id keep their 8-character floor.
 */
function isGameId(value) {
  return typeof value === "string" && value.length >= 1 && value.length <= MAX.gameId;
}

function isFiniteNumber(value) {
  return typeof value === "number" && Number.isFinite(value);
}

/** UTC day key, matching the dashboard's yyyy-MM-dd keys. */
export function dayKey(ms) {
  return new Date(ms).toISOString().slice(0, 10);
}

/**
 * Validates one batch.
 *
 * Structural problems reject the whole batch (a partial batch is the one case
 * where a retry could double-count). A bad per-event clock is the exception:
 * only that event is dropped and counted in `rejected`.
 *
 * @returns {{ok: true, installId: string, events: object[], rejected: number} | {ok: false, reason: string}}
 */
export function validateBatch(data, now) {
  if (!data || typeof data !== "object" || Array.isArray(data)) {
    return { ok: false, reason: "body must be a JSON object" };
  }
  if (data.schema !== SCHEMA_VERSION) {
    return { ok: false, reason: "unsupported schema" };
  }
  const events = data.events;
  if (!Array.isArray(events) || events.length === 0) {
    return { ok: false, reason: "events must be a non-empty array" };
  }
  if (events.length > MAX_BATCH) {
    return { ok: false, reason: "batch too large" };
  }

  const normalized = [];
  let installId = null;
  let rejected = 0;

  for (const event of events) {
    if (!event || typeof event !== "object" || Array.isArray(event)) {
      return { ok: false, reason: "event must be an object" };
    }
    const name = str(event.name);
    if (!EVENT_NAMES.has(name)) {
      return { ok: false, reason: `unknown event ${name || "(empty)"}` };
    }
    if (!isId(event.event_id)) {
      return { ok: false, reason: "missing or invalid event_id" };
    }
    if (!isId(event.install_id)) {
      return { ok: false, reason: "missing or invalid install_id" };
    }
    // One batch belongs to one installation. Mixing installs would make the
    // per-install rate limit and install bookkeeping meaningless.
    if (installId === null) installId = event.install_id;
    else if (installId !== event.install_id) {
      return { ok: false, reason: "mixed install_id in one batch" };
    }

    const ts = event.ts_client;
    if (!isFiniteNumber(ts) || Math.abs(now - ts) > MAX_CLOCK_SKEW_MS) {
      // Skip only this event. A stale event (a phone that was offline for days)
      // is dropped as acknowledged so the outbox can drain, while the rest of
      // the batch is still stored.
      rejected += 1;
      continue;
    }

    const gameId = str(event.game_id);
    if ((name === "game_start" || name === "game_end") && !isGameId(gameId)) {
      return { ok: false, reason: "missing game_id" };
    }

    let endReason = null;
    if (name === "game_end") {
      endReason = str(event.end_reason);
      if (!END_REASONS.has(endReason)) {
        return { ok: false, reason: "bad end_reason" };
      }
    }

    if (event.players !== undefined) {
      if (!Number.isInteger(event.players) || event.players < 0 || event.players > 20) {
        return { ok: false, reason: "bad players" };
      }
    }
    if (event.duration_ms !== undefined) {
      if (
        !isFiniteNumber(event.duration_ms) ||
        event.duration_ms < 0 ||
        event.duration_ms > 24 * 3600 * 1000
      ) {
        return { ok: false, reason: "bad duration_ms" };
      }
    }

    const category = CATEGORIES.has(str(event.category)) ? str(event.category) : "unknown";

    normalized.push({
      id: name === "game_end" && isId(str(event.launch_id), MAX.launchId)
        ? str(event.launch_id)
        : event.event_id,
      name,
      install_id: event.install_id,
      session_id: str(event.session_id).slice(0, MAX.sessionId) || "none",
      ts_client: Math.trunc(ts),
      app_version: str(event.app_version).slice(0, MAX.appVersion) || "unknown",
      version_code: isFiniteNumber(event.version_code) ? event.version_code : 0,
      api_level: isFiniteNumber(event.api_level) ? event.api_level : 0,
      device_class: str(event.device_class).slice(0, MAX.deviceClass) || "unknown",
      locale: str(event.locale).slice(0, MAX.locale) || "unknown",
      game_id: gameId || null,
      category: gameId ? category : null,
      mode: str(event.mode).slice(0, MAX.mode) || "menu",
      players: Number.isInteger(event.players) ? event.players : null,
      ai_support: str(event.ai_support).slice(0, MAX.aiSupport) || null,
      orientation: str(event.orientation).slice(0, MAX.orientation) || null,
      source: str(event.source).slice(0, MAX.source) || null,
      run_index: Number.isInteger(event.run_index) ? event.run_index : null,
      launch_id: isId(str(event.launch_id), MAX.launchId) ? str(event.launch_id) : null,
      duration_ms: isFiniteNumber(event.duration_ms) ? Math.trunc(event.duration_ms) : null,
      games_played: isFiniteNumber(event.games_played) ? Math.trunc(event.games_played) : null,
      mode_views: isFiniteNumber(event.mode_views) ? Math.trunc(event.mode_views) : null,
      game_count: isFiniteNumber(event.game_count) ? Math.trunc(event.game_count) : null,
      end_reason: endReason,
      from_cold_start: event.from_cold_start === true ? 1 : event.from_cold_start === false ? 0 : null,
      schema_v: SCHEMA_VERSION,
      day: dayKey(ts),
    });
  }

  return { ok: true, installId, events: normalized, rejected };
}
