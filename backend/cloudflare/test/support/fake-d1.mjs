/**
 * Minimal D1 shim over Node's built-in SQLite, so the Worker can be exercised
 * end to end without a Cloudflare account, network or deployment.
 *
 * It implements exactly the surface src/ uses: prepare().bind().first()/all()/run()
 * and batch(). Run these tests with `node --experimental-sqlite --test`.
 */

import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";
import { DatabaseSync } from "node:sqlite";

const HERE = dirname(fileURLToPath(import.meta.url));

class Statement {
  constructor(db, sql, args) {
    this.db = db;
    this.sql = sql;
    this.args = args;
  }

  bind(...args) {
    return new Statement(this.db, this.sql, args);
  }

  #statement() {
    return this.db.prepare(this.sql);
  }

  async first() {
    return this.#statement().get(...this.args) ?? null;
  }

  async all() {
    return { results: this.#statement().all(...this.args), success: true };
  }

  async run() {
    const result = this.#statement().run(...this.args);
    return { success: true, meta: { changes: Number(result.changes) } };
  }
}

export function createDatabase() {
  const db = new DatabaseSync(":memory:");
  db.exec(readFileSync(join(HERE, "..", "..", "schema.sql"), "utf8"));

  return {
    prepare(sql) {
      return new Statement(db, sql, []);
    },
    async batch(statements) {
      const results = [];
      db.exec("BEGIN");
      try {
        for (const statement of statements) results.push(await statement.run());
        db.exec("COMMIT");
      } catch (error) {
        db.exec("ROLLBACK");
        throw error;
      }
      return results;
    },
    raw: db,
  };
}

export function testEnv(overrides = {}) {
  return {
    DB: createDatabase(),
    LOCAL_TEST_MODE: "true",
    ADMIN_EMAIL: "analytics@example.com",
    FIREBASE_PROJECT_NUMBER: "940506414231",
    FIREBASE_APP_ID: "1:940506414231:android:059fe68f814a588e0c7dd2",
    FIREBASE_API_KEY: "unused-in-local-tests",
    ...overrides,
  };
}
