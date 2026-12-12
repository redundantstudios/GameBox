import test from "node:test";
import assert from "node:assert/strict";

import {
  MAX_BATCH,
  dayKey,
  validateBatch,
} from "../src/validate.js";

const NOW = Date.UTC(2026, 11, 9, 10, 0, 0);

function event(overrides = {}) {
  return {
    event_id: "11111111-1111-4111-8111-111111111111",
    name: "game_start",
    install_id: "22222222-2222-4222-8222-222222222222",
    session_id: "33333333-3333-4333-8333-333333333333",
    ts_client: NOW,
    app_version: "1.5.2",
    version_code: 9,
    api_level: 33,
    device_class: "normal",
    locale: "en_IN",
    schema_v: 1,
    game_id: "shape-fit",
    category: "1p",
    mode: "pass",
    players: 1,
    ...overrides,
  };
}

function batch(events) {
  return { schema: 1, events };
}

test("accepts a valid batch and normalises fields", () => {
  const result = validateBatch(batch([event()]), NOW);
  assert.equal(result.ok, true);
  assert.equal(result.installId, event().install_id);
  assert.equal(result.events[0].day, dayKey(NOW));
  assert.equal(result.events[0].name, "game_start");
  assert.equal(result.events[0].schema_v, 1);
});

test("rejects a wrong schema", () => {
  const result = validateBatch({ schema: 2, events: [event()] }, NOW);
  assert.equal(result.ok, false);
  assert.match(result.reason, /schema/);
});

test("rejects an unknown event name", () => {
  const result = validateBatch(batch([event({ name: "run_complete" })]), NOW);
  assert.equal(result.ok, false);
  assert.match(result.reason, /unknown event/);
});

test("rejects a batch mixing installations", () => {
  const other = event({ event_id: "44444444-4444-4444-8444-444444444444" });
  other.install_id = "55555555-5555-4555-8555-555555555555";
  const result = validateBatch(batch([event(), other]), NOW);
  assert.equal(result.ok, false);
  assert.match(result.reason, /mixed install_id/);
});

test("drops only the stale event and keeps the rest of the batch", () => {
  const old = event({ ts_client: NOW - 49 * 3600 * 1000 });
  const fresh = event({ event_id: "44444444-4444-4444-8444-444444444444" });
  const result = validateBatch(batch([old, fresh]), NOW);
  assert.equal(result.ok, true);
  assert.equal(result.rejected, 1);
  assert.equal(result.events.length, 1);
  assert.equal(result.events[0].id, fresh.event_id);
});

test("acknowledges a batch whose only event has an implausible clock", () => {
  const old = event({ ts_client: NOW - 49 * 3600 * 1000 });
  const result = validateBatch(batch([old]), NOW);
  assert.equal(result.ok, true);
  assert.equal(result.events.length, 0);
  assert.equal(result.rejected, 1);
});

test("rejects a game_end without a valid reason", () => {
  const end = event({
    name: "game_end",
    launch_id: "66666666-6666-4666-8666-666666666666",
    end_reason: "completed",
  });
  const result = validateBatch(batch([end]), NOW);
  assert.equal(result.ok, false);
  assert.match(result.reason, /end_reason/);
});

test("uses launch_id as the dedupe key for game_end", () => {
  const launch = "66666666-6666-4666-8666-666666666666";
  const end = event({ name: "game_end", launch_id: launch, end_reason: "back", duration_ms: 1000 });
  const result = validateBatch(batch([end]), NOW);
  assert.equal(result.ok, true);
  assert.equal(result.events[0].id, launch);
});

test("falls back to event_id when game_end has no launch_id", () => {
  const end = event({ name: "game_end", end_reason: "back" });
  const result = validateBatch(batch([end]), NOW);
  assert.equal(result.ok, true);
  assert.equal(result.events[0].id, end.event_id);
});

test("rejects a missing game_id on game_start", () => {
  const result = validateBatch(batch([event({ game_id: "" })]), NOW);
  assert.equal(result.ok, false);
  assert.match(result.reason, /game_id/);
});

// The games that ship in the APK with an id shorter than the 8-character floor
// the generic id rule uses. Their game_start/game_end used to be refused with a
// 400, which the client could never resolve.
const SHORT_GAME_IDS = [
  "chess",
  "ludo",
  "kiro",
  "ember",
  "mimic",
  "orrery",
  "carroms",
  "root-io",
];

test("accepts every shipped short game_id on game_start", () => {
  for (const gameId of SHORT_GAME_IDS) {
    const result = validateBatch(batch([event({ game_id: gameId })]), NOW);
    assert.equal(result.ok, true, `${gameId} must be accepted`);
    assert.equal(result.events[0].game_id, gameId);
    assert.equal(result.events[0].category, "1p");
  }
});

test("accepts every shipped short game_id on game_end", () => {
  for (const gameId of SHORT_GAME_IDS) {
    const result = validateBatch(
      batch([
        event({
          name: "game_end",
          game_id: gameId,
          launch_id: "66666666-6666-4666-8666-666666666666",
          end_reason: "in_game_menu",
          duration_ms: 1000,
        }),
      ]),
      NOW
    );
    assert.equal(result.ok, true, `${gameId} must be accepted on game_end`);
    assert.equal(result.events[0].game_id, gameId);
    assert.equal(result.events[0].end_reason, "in_game_menu");
  }
});

test("accepts a one-character game_id and still accepts a normal one", () => {
  const single = validateBatch(batch([event({ game_id: "x" })]), NOW);
  assert.equal(single.ok, true);
  assert.equal(single.events[0].game_id, "x");

  const normal = validateBatch(batch([event({ game_id: "balloon-battle" })]), NOW);
  assert.equal(normal.ok, true);
  assert.equal(normal.events[0].game_id, "balloon-battle");
});

test("still rejects an over-long or non-string game_id", () => {
  const tooLong = validateBatch(batch([event({ game_id: "g".repeat(65) })]), NOW);
  assert.equal(tooLong.ok, false);
  assert.match(tooLong.reason, /game_id/);

  const notAString = validateBatch(batch([event({ game_id: 42 })]), NOW);
  assert.equal(notAString.ok, false);
  assert.match(notAString.reason, /game_id/);

  const atCeiling = validateBatch(batch([event({ game_id: "g".repeat(64) })]), NOW);
  assert.equal(atCeiling.ok, true);
});

test("game_id relaxation does not loosen event_id or install_id", () => {
  const shortEventId = validateBatch(
    batch([event({ event_id: "abc12345".slice(0, 7) })]),
    NOW
  );
  assert.equal(shortEventId.ok, false);
  assert.match(shortEventId.reason, /event_id/);

  const shortInstall = validateBatch(batch([event({ install_id: "ludo" })]), NOW);
  assert.equal(shortInstall.ok, false);
  assert.match(shortInstall.reason, /install_id/);

  const shortLaunch = validateBatch(
    batch([
      event({
        name: "game_end",
        game_id: "chess",
        launch_id: "short",
        end_reason: "back",
      }),
    ]),
    NOW
  );
  // A short launch_id is not a hard error: the row falls back to event_id, so
  // dedupe is preserved. It must never become the id.
  assert.equal(shortLaunch.ok, true);
  assert.equal(shortLaunch.events[0].id, event().event_id);
  assert.equal(shortLaunch.events[0].launch_id, null);
});

test("rejects oversized batches", () => {
  const events = [];
  for (let i = 0; i < MAX_BATCH + 1; i += 1) {
    events.push(event({
      event_id: `77777777-7777-4777-8777-${String(i).padStart(12, "0")}`,
    }));
  }
  const result = validateBatch(batch(events), NOW);
  assert.equal(result.ok, false);
  assert.match(result.reason, /too large/);
});

test("sanitises an unknown category instead of trusting it", () => {
  const result = validateBatch(batch([event({ category: "made-up" })]), NOW);
  assert.equal(result.ok, true);
  assert.equal(result.events[0].category, "unknown");
});

test("rejects non-integer player counts", () => {
  const result = validateBatch(batch([event({ players: 2.5 })]), NOW);
  assert.equal(result.ok, false);
  assert.match(result.reason, /players/);
});

test("rejects a body that is not an object", () => {
  const result = validateBatch([], NOW);
  assert.equal(result.ok, false);
});
