/**
 * End-to-end tests for the free-tier backend, run entirely offline against an
 * in-memory D1. They exercise the real Worker router, validation, dedupe,
 * rate limiting, rollups and the metrics endpoint.
 */

import test from "node:test";
import assert from "node:assert/strict";

import worker from "../src/index.js";
import { rollupDay } from "../src/rollup.js";
import { testEnv } from "./support/fake-d1.mjs";

const INSTALL = "22222222-2222-4222-8222-222222222222";
const SESSION = "33333333-3333-4333-8333-333333333333";
// The Worker stamps ts_server with the real clock and validates |now - ts_client|
// against a 48 h window, so tests must speak in real time too. NOW is fixed for
// the whole file (one minute in the past) and DAY is derived from it.
const NOW = Date.now() - 60_000;
const DAY = new Date(NOW).toISOString().slice(0, 10);
const NEXT_DAY = new Date(NOW + 86_400_000).toISOString().slice(0, 10);

function event(id, name, overrides = {}) {
  return {
    event_id: id,
    name,
    install_id: INSTALL,
    session_id: SESSION,
    ts_client: NOW,
    app_version: "1.5.2",
    version_code: 9,
    api_level: 33,
    device_class: "normal",
    locale: "en_IN",
    schema_v: 1,
    ...overrides,
  };
}

const START = event("11111111-1111-4111-8111-111111111111", "game_start", {
  game_id: "shape-fit",
  category: "1p",
  mode: "pass",
  players: 1,
});

const END = event("44444444-4444-4444-8444-444444444444", "game_end", {
  game_id: "shape-fit",
  category: "1p",
  mode: "pass",
  players: 1,
  launch_id: "55555555-5555-4555-8555-555555555555",
  end_reason: "in_game_menu",
  duration_ms: 25_000,
});

function ingest(body, env, token = "app-check-token") {
  return worker.fetch(
    new Request("http://localhost:8787/v1/ingest", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "CF-Connecting-IP": "203.0.113.7",
        ...(token ? { "X-Firebase-AppCheck": token } : {}),
      },
      body: JSON.stringify(body),
    }),
    env
  );
}

async function metrics(env, from = DAY, to = DAY) {
  return worker.fetch(
    new Request(
      `http://localhost:8787/v1/metrics?from=${from}&to=${to}`,
      { headers: { Authorization: `Bearer local-test-token-xxxxxxxxxxxxxxxx` } }
    ),
    env
  );
}

test("health and config respond without credentials", async () => {
  const env = testEnv();
  const health = await worker.fetch(new Request("http://localhost:8787/health"), env);
  assert.equal(health.status, 200);
  assert.equal((await health.json()).ok, true);

  const config = await worker.fetch(new Request("http://localhost:8787/v1/config"), env);
  assert.deepEqual(await config.json(), { email: "analytics@example.com" });
});

test("ingest rejects a batch without an App Check token", async () => {
  const env = testEnv({ LOCAL_TEST_MODE: "false" });
  const response = await ingest({ schema: 1, events: [START] }, env, null);
  assert.equal(response.status, 401);
  assert.match((await response.json()).error, /App Check/);
});

test("metrics rejects a request without a bearer token", async () => {
  const env = testEnv({ LOCAL_TEST_MODE: "false" });
  const response = await worker.fetch(
    new Request(`http://localhost:8787/v1/metrics?from=${DAY}&to=${DAY}`),
    env
  );
  assert.equal(response.status, 401);
});

test("ingest stores a batch and a replay is deduplicated", async () => {
  const env = testEnv();

  const first = await ingest({ schema: 1, events: [START, END] }, env);
  assert.equal(first.status, 200);
  assert.deepEqual(await first.json(), { accepted: 2, duplicates: 0, rejected: 0 });

  const replay = await ingest({ schema: 1, events: [START, END] }, env);
  assert.equal(replay.status, 200);
  assert.deepEqual(await replay.json(), { accepted: 0, duplicates: 2, rejected: 0 });

  const count = await env.DB.prepare("SELECT COUNT(*) AS n FROM events").first();
  assert.equal(count.n, 2);
});

test("rollup produces the dashboard's exact metric shape", async () => {
  const env = testEnv();
  await ingest({ schema: 1, events: [START, END] }, env);
  await worker.scheduled({}, env);

  const response = await metrics(env);
  assert.equal(response.status, 200);
  const body = await response.json();
  assert.equal(body.days.length, 1);

  const day = body.days[0];
  assert.equal(day.day, DAY);
  assert.equal(day.activeInstalls, 1);
  assert.equal(day.newInstalls, 1);
  assert.equal(day.returningInstalls, 0);
  assert.equal(day.gameStarts, 1);
  assert.equal(day.endedInGame, 1);
  assert.equal(day.endedBack, 0);
  assert.equal(day.unknownEnds, 0);
  assert.equal(day.games["shape-fit"].starts, 1);
  assert.equal(day.games["shape-fit"].totalMs, 25_000);
  assert.equal(day.games["shape-fit"].playersSum, 1);
  assert.equal(day.categories["1p"], 1);
  assert.equal(day.modes["pass"], 1);
  assert.equal(typeof day.updatedAt, "number");
});

test("a run with no end is reported as an absence, not an outcome", async () => {
  const env = testEnv();
  await ingest({ schema: 1, events: [START] }, env);
  await worker.scheduled({}, env);

  // The raw row genuinely has no game_end: no completion is invented.
  const day = (await (await metrics(env)).json()).days[0];
  assert.equal(day.gameStarts, 1);
  assert.equal(day.endedInGame + day.endedBack, 0);
  assert.equal(day.unknownEnds, 1);
});

test("a second installation on a later day is new, the first returns", async () => {
  const env = testEnv();
  await ingest({ schema: 1, events: [START] }, env);
  await rollupDay(env, DAY);

  const later = NOW + 86_400_000;
  const other = "66666666-6666-4666-8666-666666666666";
  await ingest(
    {
      schema: 1,
      events: [
        event("77777777-7777-4777-8777-777777777777", "home_view", {
          install_id: other,
          ts_client: later,
        }),
      ],
    },
    env
  );
  await ingest(
    {
      schema: 1,
      events: [
        event("88888888-8888-4888-8888-888888888888", "home_view", { ts_client: later }),
      ],
    },
    env
  );
  await rollupDay(env, NEXT_DAY);

  const days = (await (await metrics(env, DAY, NEXT_DAY)).json()).days;
  const second = days.find((d) => d.day === NEXT_DAY);
  assert.equal(second.activeInstalls, 2);
  assert.equal(second.newInstalls, 1);
  assert.equal(second.returningInstalls, 1);
  assert.equal(second.homeViews, 2);
});

test("rate limit returns 429 once an installation exceeds its budget", async () => {
  const env = testEnv();
  let last = null;
  for (let i = 0; i < 13; i += 1) {
    const id = `99999999-9999-4999-8999-${String(i).padStart(12, "0")}`;
    last = await ingest({ schema: 1, events: [event(id, "home_view")] }, env);
  }
  assert.equal(last.status, 429);
  assert.equal(last.headers.get("Retry-After"), "60");
});

test("invalid payloads are rejected before touching storage", async () => {
  const env = testEnv();
  const cases = [
    [{ schema: 2, events: [START] }, /schema/],
    [{ schema: 1, events: [{ ...START, name: "purchase" }] }, /unknown event/],
    [{ schema: 1, events: [{ ...START, game_id: "" }] }, /game_id/],
    [{ schema: 1, events: [{ ...END, name: "game_end", end_reason: "quit" }] }, /end_reason/],
  ];

  for (const [body, pattern] of cases) {
    const response = await ingest(body, env);
    assert.equal(response.status, 400, JSON.stringify(body));
    assert.match((await response.json()).error, pattern);
  }

  const count = await env.DB.prepare("SELECT COUNT(*) AS n FROM events").first();
  assert.equal(count.n, 0);
});

test("a stale event no longer wedges the outbox: it is dropped, the rest stored", async () => {
  const env = testEnv();
  const stale = { ...START, ts_client: NOW - 72 * 3600 * 1000 };
  const fresh = event("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "home_view");

  const response = await ingest({ schema: 1, events: [stale, fresh] }, env);
  assert.equal(response.status, 200);
  assert.deepEqual(await response.json(), { accepted: 1, duplicates: 0, rejected: 1 });

  const count = await env.DB.prepare("SELECT COUNT(*) AS n FROM events").first();
  assert.equal(count.n, 1);

  // A batch of nothing but stale events is still acknowledged, so the client
  // clears them instead of retrying them forever.
  const onlyStale = await ingest(
    {
      schema: 1,
      events: [
        {
          ...START,
          event_id: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
          ts_client: NOW - 72 * 3600 * 1000,
        },
      ],
    },
    env
  );
  assert.equal(onlyStale.status, 200);
  assert.deepEqual(await onlyStale.json(), { accepted: 0, duplicates: 0, rejected: 1 });
  const after = await env.DB.prepare("SELECT COUNT(*) AS n FROM events").first();
  assert.equal(after.n, 1);
});

test("installs.last_seen advances on every accepted batch", async () => {
  const env = testEnv();
  await ingest({ schema: 1, events: [START] }, env);
  const first = await env.DB.prepare(
    "SELECT first_day, last_seen FROM installs WHERE install_id = ?"
  ).bind(INSTALL).first();

  const later = event("cccccccc-cccc-4ccc-8ccc-cccccccccccc", "home_view", {
    ts_client: NOW + 60_000,
  });
  // Let the wall clock move so the second batch's ts_server is strictly later.
  await new Promise((resolve) => setTimeout(resolve, 15));
  await ingest({ schema: 1, events: [later] }, env);
  const second = await env.DB.prepare(
    "SELECT first_day, last_seen FROM installs WHERE install_id = ?"
  ).bind(INSTALL).first();

  assert.equal(second.first_day, first.first_day);
  assert.ok(second.last_seen > first.last_seen, "last_seen must move forward");
});

test("metrics range is validated", async () => {
  const env = testEnv();
  assert.equal((await metrics(env, "2026-12-09", "2026-12-01")).status, 400);
  assert.equal((await metrics(env, "yesterday", "today")).status, 400);
  assert.equal((await metrics(env, "2020-01-01", "2026-12-09")).status, 400);
});

test("ingest accepts game events for every shipped short game id, and rollups show them", async () => {
  const env = testEnv();
  const short = ["chess", "ludo", "kiro", "ember", "mimic", "orrery", "carroms", "root-io"];

  for (let i = 0; i < short.length; i += 1) {
    const id = `dddddddd-dddd-4ddd-8ddd-${String(i).padStart(12, "0")}`;
    const launch = `eeeeeeee-eeee-4eee-8eee-${String(i).padStart(12, "0")}`;
    const start = event(id, "game_start", { game_id: short[i], players: 1 });
    const end = event(`ffffffff-ffff-4fff-8fff-${String(i).padStart(12, "0")}`, "game_end", {
      game_id: short[i],
      launch_id: launch,
      players: 1,
      end_reason: "back",
      duration_ms: 5000,
    });

    const response = await ingest({ schema: 1, events: [start, end] }, env);
    assert.equal(response.status, 200, `${short[i]} must not be rejected`);
    assert.deepEqual(await response.json(), { accepted: 2, duplicates: 0, rejected: 0 });
  }

  const stored = await env.DB.prepare(
    "SELECT game_id, COUNT(*) AS n FROM events WHERE name = 'game_start' GROUP BY game_id ORDER BY game_id"
  ).all();
  assert.deepEqual(
    stored.results.map((row) => row.game_id),
    [...short].sort()
  );

  await worker.scheduled({}, env);
  const day = (await (await metrics(env)).json()).days[0];
  assert.equal(day.gameStarts, 8);
  assert.equal(day.endedBack, 8);
  for (const gameId of short) {
    assert.equal(day.games[gameId].starts, 1, `${gameId} must appear in the rollup`);
    assert.equal(day.games[gameId].totalMs, 5000);
  }
});

test("old raw events are pruned by the scheduled cleanup", async () => {
  const env = testEnv();
  await ingest({ schema: 1, events: [START] }, env);
  await env.DB.prepare("UPDATE events SET ts_server = ?").bind(NOW - 100 * 86400000).run();
  await worker.scheduled({}, env);
  const count = await env.DB.prepare("SELECT COUNT(*) AS n FROM events").first();
  assert.equal(count.n, 0);
});
