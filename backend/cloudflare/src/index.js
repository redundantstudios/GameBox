/**
 * GameBox analytics Worker (Cloudflare free plan).
 *
 * Routes:
 *   POST /v1/ingest     telemetry batch  - requires App Check
 *   GET  /v1/metrics    pre-aggregated   - requires admin Firebase ID token
 *   POST /v1/rollup     recompute days   - requires admin Firebase ID token
 *   GET  /v1/config     admin sign-in address (public configuration)
 *   GET  /health        liveness
 *
 * There are no Cloud Functions and no Firestore. Firebase supplies identity
 * only (Auth + App Check, both free on Spark); D1 stores events and rollups.
 *
 * Nothing is trusted from the client: App Check is verified with Google, the
 * admin token with Identity Toolkit, every event is schema-checked, batches are
 * rate-limited, and inserts are idempotent on the event id.
 */

import { LIMITS, MAX_BODY_BYTES, validateBatch } from "./validate.js";
import { localTestMode, requireAdmin, verifyAppCheck } from "./auth.js";
import { cleanup, rollupRecent } from "./rollup.js";

function json(body, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      "X-Content-Type-Options": "nosniff",
      ...extraHeaders,
    },
  });
}

/** Increments a bucket for the current minute and returns the new count. */
async function bumpRate(env, bucket, minute, amount) {
  const row = await env.DB.prepare(
    `INSERT INTO rate_limits (bucket, window_start, count) VALUES (?, ?, ?)
     ON CONFLICT(bucket) DO UPDATE SET
       count = CASE
         WHEN rate_limits.window_start = excluded.window_start
         THEN rate_limits.count + excluded.count
         ELSE excluded.count
       END,
       window_start = excluded.window_start
     RETURNING count`
  ).bind(bucket, minute, amount).first();
  return Number(row?.count) || 0;
}

/**
 * A rejected ingest is logged, because otherwise a broken client is
 * indistinguishable from a client that never ran: the app only writes a
 * logcat line, and the phone is not reachable from here. This is what would
 * have surfaced the 1.5.2 "App Check not installed" outage in minutes.
 */
function ingestRejected(stage, reason, status, extraHeaders) {
  console.warn("ingest rejected", { stage, status, reason });
  return json({ error: reason }, status, extraHeaders);
}

async function handleIngest(request, env) {
  const appCheck = await verifyAppCheck(request, env);
  if (!appCheck.ok) {
    return ingestRejected("appcheck", appCheck.reason, appCheck.status);
  }

  const length = Number(request.headers.get("content-length") || 0);
  if (length > MAX_BODY_BYTES) {
    return ingestRejected("body", "body too large", 413);
  }

  let raw;
  try {
    raw = await request.text();
  } catch {
    return ingestRejected("body", "unreadable body", 400);
  }
  if (raw.length > MAX_BODY_BYTES) {
    return ingestRejected("body", "body too large", 413);
  }

  let data;
  try {
    data = JSON.parse(raw);
  } catch {
    return ingestRejected("body", "invalid JSON", 400);
  }

  const now = Date.now();
  const checked = validateBatch(data, now);
  if (!checked.ok) {
    return ingestRejected("validate", checked.reason, 400);
  }

  // Every event in the batch had an implausible clock. Nothing to store, and
  // the client should still clear them (they are acknowledged as rejected) so
  // the outbox drains.
  if (checked.events.length === 0) {
    console.warn("ingest dropped stale events", {
      stage: "timestamp",
      rejected: checked.rejected,
    });
    return json({ accepted: 0, duplicates: 0, rejected: checked.rejected }, 200);
  }

  const minute = Math.floor(now / 60000);
  const ip = request.headers.get("CF-Connecting-IP") || "";

  const eventsThisMinute = await bumpRate(
    env, `e:${checked.installId}:${minute}`, minute, checked.events.length
  );
  const requestsThisMinute = await bumpRate(
    env, `r:${checked.installId}:${minute}`, minute, 1
  );
  const ipThisMinute = ip
    ? await bumpRate(env, `i:${ip}:${minute}`, minute, 1)
    : 0;

  if (
    eventsThisMinute > LIMITS.eventsPerMinutePerInstall ||
    requestsThisMinute > LIMITS.requestsPerMinutePerInstall ||
    ipThisMinute > LIMITS.requestsPerMinutePerIp
  ) {
    return ingestRejected("rate-limit", "rate limit exceeded", 429, {
      "Retry-After": "60",
    });
  }

  const day = checked.events[0].day;
  const statements = [];

  for (const e of checked.events) {
    statements.push(
      env.DB.prepare(
        `INSERT OR IGNORE INTO events (
           id, name, install_id, session_id, ts_client, ts_server, app_version,
           version_code, api_level, device_class, locale, game_id, category,
           mode, players, ai_support, orientation, source, run_index, launch_id,
           duration_ms, games_played, mode_views, game_count, end_reason,
           from_cold_start, schema_v, day
         ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)`
      ).bind(
        e.id, e.name, e.install_id, e.session_id, e.ts_client, now, e.app_version,
        e.version_code, e.api_level, e.device_class, e.locale, e.game_id,
        e.category, e.mode, e.players, e.ai_support, e.orientation, e.source,
        e.run_index, e.launch_id, e.duration_ms, e.games_played, e.mode_views,
        e.game_count, e.end_reason, e.from_cold_start, e.schema_v, e.day
      )
    );
  }

  // One install row (first day is never overwritten) and one row for the day.
  // installs.first_day is the authoritative source; daily_install mirrors it.
  // last_seen must move forward on every accepted batch: INSERT OR IGNORE left
  // it frozen at the first upload, so the row could never show recent activity.
  statements.push(
    env.DB.prepare(
      `INSERT INTO installs (install_id, first_day, last_seen)
       VALUES (?, ?, ?)
       ON CONFLICT(install_id) DO UPDATE SET
         last_seen = CASE
           WHEN excluded.last_seen > installs.last_seen THEN excluded.last_seen
           ELSE installs.last_seen
         END`
    ).bind(checked.installId, day, now)
  );
  // After ensuring the install exists, add today's daily_install row with
  // the install's actual first_day (not the current day).
  statements.push(
    env.DB.prepare(
      `INSERT OR IGNORE INTO daily_install (day, install_id, first_day)
       SELECT ?, ?, COALESCE(first_day, ?) FROM installs WHERE install_id = ?`
    ).bind(day, checked.installId, day, checked.installId)
  );

  let results;
  try {
    results = await env.DB.batch(statements);
  } catch (error) {
    // Nothing leaves the client queue on a 500, so a transient D1 failure is
    // retried rather than silently dropping events.
    console.error("ingest batch failed", error);
    return json({ error: "storage unavailable" }, 500);
  }

  let accepted = 0;
  for (let i = 0; i < checked.events.length; i += 1) {
    accepted += Number(results[i]?.meta?.changes || 0);
  }
  const duplicates = checked.events.length - accepted;

  if (checked.rejected > 0) {
    // Old events from a long-offline phone are dropped individually so the
    // outbox can drain; log the count so a backlog is visible in Worker Logs.
    console.warn("ingest dropped stale events", {
      stage: "timestamp",
      rejected: checked.rejected,
    });
  }

  return json({ accepted, duplicates, rejected: checked.rejected }, 200);
}

const DAY = /^\d{4}-\d{2}-\d{2}$/;

async function handleMetrics(request, env) {
  const admin = await requireAdmin(request, env);
  if (!admin.ok) return json({ error: admin.reason }, admin.status);

  const url = new URL(request.url);
  const from = url.searchParams.get("from") || "";
  const to = url.searchParams.get("to") || "";
  if (!DAY.test(from) || !DAY.test(to) || from > to) {
    return json({ error: "from and to must be yyyy-MM-dd" }, 400);
  }
  const span = (Date.parse(`${to}T00:00:00Z`) - Date.parse(`${from}T00:00:00Z`)) / 86400000;
  if (span < 0 || span > 366) {
    return json({ error: "range too large" }, 400);
  }

  try {
    const result = await env.DB.prepare(
      `SELECT day, json FROM metrics_daily WHERE day >= ? AND day <= ? ORDER BY day`
    ).bind(from, to).all();
    const days = (result.results || []).map((row) => JSON.parse(row.json));
    return json({ days, generatedAt: Date.now() });
  } catch (error) {
    console.error("metrics read failed", error);
    return json({ error: "metrics unavailable" }, 500);
  }
}

/**
 * Recomputes today and the previous two days. Admin-only: the dashboard calls
 * it after ingest so a fresh upload shows up without waiting for the cron.
 */
async function handleRollup(request, env) {
  const admin = await requireAdmin(request, env);
  if (!admin.ok) return json({ error: admin.reason }, admin.status);

  try {
    const days = await rollupRecent(env);
    return json({
      days: days.map((d) => ({
        day: d.day,
        activeInstalls: d.activeInstalls,
        gameStarts: d.gameStarts,
      })),
    });
  } catch (error) {
    console.error("rollup failed", error);
    return json({ error: "rollup unavailable" }, 500);
  }
}

async function handleConfig(env) {
  if (!env.ADMIN_EMAIL) return json({ error: "not configured" }, 503);
  return json({ email: env.ADMIN_EMAIL });
}

/**
 * Public minimum-version policy for the mandatory update gate.
 *
 * Play's inAppUpdatePriority propagates through the Play Store app's
 * metadata cache, which can lag a rollout by up to ~24 hours - during
 * that window every device reads priority 0 and the app-side gate lets
 * an outdated build through. This endpoint is the independent, instant
 * answer: set MIN_VERSION_CODE to the versionCode a release must have,
 * and every client that can reach the Worker sees it immediately.
 *
 * Public by design: it carries no user data, no identifiers, nothing
 * per-request. A bare number, cacheable at the edge.
 *
 * Change it with `npx wrangler deploy` after editing MIN_VERSION_CODE in
 * wrangler.toml (a var, not a secret).
 */
async function handleAppConfig(env) {
  const minVersionCode = Number(env.MIN_VERSION_CODE) || 0;
  return new Response(JSON.stringify({ minVersionCode }), {
    status: 200,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      // Short shared edge cache: instant for the fleet, but a changed
      // value reaches every device within a minute of a deploy.
      "Cache-Control": "public, max-age=60",
      "X-Content-Type-Options": "nosniff",
    },
  });
}

export default {
  async fetch(request, env) {
    try {
      const url = new URL(request.url);

      if (request.method === "GET" && url.pathname === "/health") {
        return json({ ok: true, service: "gamebox-analytics", localTest: localTestMode(request, env) });
      }
      if (request.method === "GET" && url.pathname === "/v1/config") {
        return handleConfig(env);
      }
      if (request.method === "GET" && url.pathname === "/v1/app-config") {
        return handleAppConfig(env);
      }
      if (request.method === "POST" && url.pathname === "/v1/ingest") {
        return await handleIngest(request, env);
      }
      if (request.method === "GET" && url.pathname === "/v1/metrics") {
        return await handleMetrics(request, env);
      }
      if (request.method === "POST" && url.pathname === "/v1/rollup") {
        return await handleRollup(request, env);
      }
      return json({ error: "not found" }, 404);
    } catch (error) {
      // Never leak internals (including stack traces) to a client.
      console.error("unhandled error", error);
      return json({ error: "internal error" }, 500);
    }
  },

  async scheduled(controller, env) {
    const metrics = await rollupRecent(env);
    await cleanup(env);
    console.log(
      `rollup ${metrics.map((m) => `${m.day}:${m.activeInstalls}/${m.gameStarts}`).join(" ")}`
    );
  },
};
