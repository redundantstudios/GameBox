/**
 * Aggregation. One small JSON row per day is all the dashboard ever reads, so
 * a 90-day view costs one D1 query with at most 90 rows.
 *
 * The shape here MUST match the Android parser in
 * app/src/main/java/com/redundantstudios/arcade/admin/AdminRepository.kt.
 *
 * Definitions that matter:
 *   - ACTIVE INSTALLATIONS: distinct install_ids with at least one event that
 *     day. An install is a random UUID; it is not a person.
 *   - NEW: first_day == day. RETURNING = active - new.
 *   - UNKNOWN ENDS: starts minus end rows. An absence of data is reported as
 *     an absence, never as "abandoned" or "failed".
 *   - No completion metric exists; games do not report results yet.
 */

import { dayKey } from "./validate.js";

async function rows(env, sql, ...args) {
  const result = await env.DB.prepare(sql).bind(...args).all();
  return result.results || [];
}

async function one(env, sql, ...args) {
  return (await env.DB.prepare(sql).bind(...args).first()) || {};
}

function shiftDay(day, days) {
  return dayKey(Date.parse(`${day}T00:00:00.000Z`) + days * 86400000);
}

export async function rollupDay(env, day) {
  const byName = Object.create(null);
  for (const row of await rows(
    env,
    `SELECT name, COUNT(*) AS n, COALESCE(SUM(duration_ms), 0) AS ms
       FROM events WHERE day = ? GROUP BY name`,
    day
  )) {
    byName[row.name] = { count: Number(row.n) || 0, ms: Number(row.ms) || 0 };
  }

  const games = Object.create(null);
  const categories = Object.create(null);
  const modes = Object.create(null);

  const starts = await rows(
    env,
    `SELECT game_id, category, mode, COUNT(*) AS n,
            COALESCE(SUM(players), 0) AS players_sum,
            COUNT(players) AS players_count
       FROM events WHERE day = ? AND name = 'game_start'
      GROUP BY game_id, category, mode`,
    day
  );

  let gameStarts = 0;
  for (const row of starts) {
    const id = row.game_id || "unknown";
    const count = Number(row.n) || 0;
    const game = games[id] || (games[id] = {
      starts: 0, endedInGame: 0, endedBack: 0, totalMs: 0, playersSum: 0, playersCount: 0,
    });
    game.starts += count;
    game.playersSum += Number(row.players_sum) || 0;
    game.playersCount += Number(row.players_count) || 0;
    gameStarts += count;

    const category = row.category || "unknown";
    categories[category] = (categories[category] || 0) + count;
    const mode = row.mode || "menu";
    modes[mode] = (modes[mode] || 0) + count;
  }

  let endedInGame = 0;
  let endedBack = 0;
  const ends = await rows(
    env,
    `SELECT game_id, end_reason, COUNT(*) AS n, COALESCE(SUM(duration_ms), 0) AS ms
       FROM events WHERE day = ? AND name = 'game_end'
      GROUP BY game_id, end_reason`,
    day
  );
  for (const row of ends) {
    const id = row.game_id || "unknown";
    const count = Number(row.n) || 0;
    const game = games[id] || (games[id] = {
      starts: 0, endedInGame: 0, endedBack: 0, totalMs: 0, playersSum: 0, playersCount: 0,
    });
    game.totalMs += Number(row.ms) || 0;
    if (row.end_reason === "in_game_menu") {
      game.endedInGame += count;
      endedInGame += count;
    } else {
      // "back" and "unknown" both mean the shell saw the screen go away; only
      // "in_game_menu" is a deliberate exit through the game's own menu.
      game.endedBack += count;
      endedBack += count;
    }
  }

  const active = Number((await one(
    env,
    `SELECT COUNT(*) AS n FROM daily_install WHERE day = ?`,
    day
  )).n) || 0;
  const fresh = Number((await one(
    env,
    `SELECT COUNT(*) AS n FROM daily_install WHERE day = ? AND first_day = ?`,
    day, day
  )).n) || 0;

  const retention = { d1: 0, d7: 0, d30: 0, cohort1: 0, cohort7: 0, cohort30: 0 };
  for (const days of [1, 7, 30]) {
    const target = shiftDay(day, -days);
    const cohort = Number((await one(
      env,
      `SELECT COUNT(*) AS n FROM installs WHERE first_day = ?`,
      target
    )).n) || 0;
    const returned = Number((await one(
      env,
      `SELECT COUNT(*) AS n FROM daily_install WHERE day = ? AND first_day = ?`,
      day, target
    )).n) || 0;
    retention[`d${days}`] = returned;
    retention[`cohort${days}`] = cohort;
  }

  const metrics = {
    day,
    activeInstalls: active,
    newInstalls: fresh,
    returningInstalls: Math.max(0, active - fresh),
    sessions: byName["session_start"]?.count || 0,
    sessionMs: byName["session_end"]?.ms || 0,
    homeViews: byName["home_view"]?.count || 0,
    modeViews: byName["mode_view"]?.count || 0,
    gameStarts,
    endedInGame,
    endedBack,
    // Absence, not an outcome. Clamped because a run that started yesterday
    // can legitimately end today.
    unknownEnds: Math.max(0, gameStarts - endedInGame - endedBack),
    games,
    categories,
    modes,
    retention,
    updatedAt: Date.now(),
  };

  await env.DB.prepare(
    `INSERT INTO metrics_daily (day, json, updated_at) VALUES (?, ?, ?)
     ON CONFLICT(day) DO UPDATE SET json = excluded.json, updated_at = excluded.updated_at`
  ).bind(day, JSON.stringify(metrics), Date.now()).run();

  return metrics;
}

/** Recomputes today and the previous two days (late events, retention). */
export async function rollupRecent(env, now = Date.now()) {
  const today = dayKey(now);
  const done = [];
  for (const offset of [0, 1, 2]) {
    done.push(await rollupDay(env, shiftDay(today, -offset)));
  }
  return done;
}

/** 90-day raw retention + stale rate-limit rows. Runs on the same cron. */
export async function cleanup(env, now = Date.now()) {
  await env.DB.prepare(`DELETE FROM events WHERE ts_server < ?`)
    .bind(now - 90 * 86400000)
    .run();
  await env.DB.prepare(`DELETE FROM rate_limits WHERE window_start < ?`)
    .bind(Math.floor(now / 60000) - 120)
    .run();
  await env.DB.prepare(`DELETE FROM daily_install WHERE day < ?`)
    .bind(dayKey(now - 400 * 86400000))
    .run();
}
