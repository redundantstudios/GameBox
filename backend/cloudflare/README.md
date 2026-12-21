# GameBox analytics — free-tier backend (Cloudflare Worker + D1)

**No Blaze plan. No payment method. No Cloud Functions. No Firestore.**

Firebase is used only for identity, which is free on the Spark plan:

| Piece | Service | Free? |
|---|---|---|
| Admin sign-in | Firebase Auth (email/password) | yes |
| Admin authorisation | custom claim `admin` + Google token lookup | yes |
| Client attestation | Firebase App Check (Play Integrity / debug) | yes |
| Ingestion, validation, dedupe, rate limits, aggregation, dashboard reads | Cloudflare Worker + D1 | yes (free plan) |

Cloud Functions cannot be deployed on Spark, so the old `firebase/functions`
implementation was removed rather than left as a script that cannot run.
Firestore is no longer used at all.

```
Android app ──(App Check token)──► POST /v1/ingest ──► D1 events + installs
      │                                                  │
      │                                     cron every 15 min
      │                                                  ▼
      └──(Firebase ID token)───────► GET /v1/metrics ◄── D1 metrics_daily
                                     POST /v1/rollup ──► recompute last 3 days
```

---

## 1. Security model (all enforced server-side)

- **Ingest requires a Firebase App Check token.** The Worker exchanges the
  service-account key for a Google access token and calls
  `firebaseappcheck.googleapis.com/...:verifyAppCheckToken`. A request without a
  token minted by Play Integrity (release) or a registered debug token is
  rejected with 401. Nothing in the APK can forge that verdict.
- **Admin reads require a Firebase ID token whose `admin` custom claim is
  true.** The Worker verifies the token with Google's Identity Toolkit using the
  public Web API key; it does not decode the JWT locally. A successful password
  without the claim gets 403. The configured admin email is checked as well.
- **Every event is schema-validated.** Closed event list, single `install_id`
  per batch, required fields, bounded string lengths, integer player counts,
  duration ≤ 24 h, and client timestamps within ±48 h of server time.
- **Deduplication is in the database.** `events.id` is the primary key: the
  `event_id` for normal events, the `launch_id` for `game_end`. A retried batch
  uses `INSERT OR IGNORE`, so network retries cannot double-count.
- **Rate limits are server-side and per installation and per IP** (120 events
  and 12 requests per minute per install, 60 requests/minute per IP). Exceeding
  returns 429 with `Retry-After`.
- **Privacy:** only a random install UUID, anonymous gameplay fields and app
  version. No name, email, phone, advertising id, device serial or account id is
  accepted or stored. Raw events are deleted after 90 days.
- **No completion/abandonment metric** is invented. Unknown endings are
  reported as an absence (`gameStarts − ends`), never as a failure.
- **No crash/ANR data.** Android Vitals remains authoritative.

`LOCAL_TEST_MODE` only bypasses the two checks for requests whose hostname is
`localhost`/`127.0.0.1`, so it is inert on a deployed Worker. Keep it `false`
in production regardless.

---

## 2. Firebase console setup (Spark, free)

Project: `redundant-studios-gamebox` (from `app/google-services.json`).

1. **Authentication → Sign-in method → Email/Password → Enable.**
2. **Authentication → Users → Add user**: the one shared admin account
   (e.g. `redundantstudios79@gmail.com`). Generate a 24+ character password and
   store it only in the shared Bitwarden item. Do not commit it.
3. **App Check → Apps**: register the Android app for **Play Integrity**.
   - Enable the Play Integrity API for the project in Google Cloud Console when
     prompted (free).
   - Debug builds print a debug token in logcat. Add it under
     **App Check → Manage debug tokens**. Never commit a debug token.
4. **Project settings → Service accounts → Generate new private key.** This
   downloads a JSON key. It is used for two things:
   - Worker secret `GOOGLE_SERVICE_ACCOUNT` (App Check verification);
   - `tools/set-admin-claim.mjs` (set the `admin` claim).
   Keep it out of Git and delete local copies when done.
5. **No billing account, no Blaze upgrade, no Firestore, no Functions.**

Grant the claim (free, direct REST, no Cloud Functions):

```bash
cd backend/cloudflare
node tools/set-admin-claim.mjs C:\path\to\service-account.json redundantstudios79@gmail.com
```

Then sign out/in on the device. Revoke with `--remove` and
`admin.auth().revokeRefreshTokens` equivalent (or delete/recreate the user).

---

## 3. Deploy the Worker (free plan)

```bash
cd backend/cloudflare
npm install                              # wrangler only, dev dependency
npx wrangler login
npx wrangler d1 create gamebox-analytics # copy the database_id
# paste database_id into wrangler.toml

npx wrangler d1 execute gamebox-analytics --remote --file=schema.sql

# Service-account JSON as a secret (paste the whole file, one line):
npx wrangler secret put GOOGLE_SERVICE_ACCOUNT

npx wrangler deploy
```

Check that it is up:

```bash
curl https://gamebox-analytics.<subdomain>.workers.dev/health
# {"ok":true,"service":"gamebox-analytics","localTest":false}
```

The cron trigger (`*/15 * * * *`) is created by `wrangler deploy`; it rebuilds
today and the previous two days, then prunes raw events older than 90 days.

---

## 4. Point the app at the Worker

The origin is build configuration, not a secret. The deployed Worker
`https://gamebox-analytics.redundantstudios79.workers.dev` is compiled into
**both** debug and release builds by default (`app/build.gradle`), so cloud
uploads and the admin dashboard work without extra flags. To point a local
build at another deployment, override it at build time:

```bash
.\gradlew.bat :app:assembleDebug -PanalyticsBaseUrl=https://gamebox-analytics.<subdomain>.workers.dev
```

or set `ANALYTICS_BASE_URL` in the environment before building. A blank
override falls back to the deployed Worker rather than shipping an
unconfigured build.

`app/google-services.json` is required for Auth and App Check. It is project
configuration (its API key is public and ships in every APK); it can be
committed. The service-account JSON must not be.

---

## 5. Verify

1. Install a **debug** build. Open the app, play a game, background it.
2. Register the debug App Check token if you have not already.
3. Check D1: `npx wrangler d1 execute gamebox-analytics --remote --command "SELECT name, COUNT(*) FROM events GROUP BY name"`
4. Footer ×7 → password → dashboard shows today's numbers.
5. Negative tests:
   - `curl -X POST .../v1/ingest -d '{}'` → 401 (no App Check).
   - `curl .../v1/metrics` → 401 (no token).
   - A non-admin Firebase user gets 403 on `/v1/metrics`, even after a correct
     password.
6. For local integration tests without cloud credentials:

```bash
npm test                                  # validation unit tests (no network)
npx wrangler dev --local --var LOCAL_TEST_MODE:true
# in another shell:
npx wrangler d1 execute gamebox-analytics --local --file=schema.sql
curl -X POST http://localhost:8787/v1/ingest \
  -H 'Content-Type: application/json' \
  -d '{"schema":1,"events":[{"event_id":"11111111-1111-4111-8111-111111111111","name":"game_start","install_id":"22222222-2222-4222-8222-222222222222","ts_client":'$(date +%s000)',"game_id":"shape-fit","players":1}]}'
curl -H 'Authorization: Bearer local-test-token-xxxxxxxxxxxxxxxx' \
  'http://localhost:8787/v1/metrics?from=2026-01-01&to=2030-01-01'
```

---

## 6. Free-tier limits (Cloudflare + Firebase Spark)

- **Workers free:** 100,000 requests/day, 10 ms CPU per invocation, Cron
  Triggers included. A batch upload is one request; the app batches up to 50
  events and flushes at 20 queued. Dashboard reads are a handful/day.
- **D1 free:** 5 GB storage, 5,000,000 rows read/day, 100,000 rows written/day.
  Each event is one insert; install bookkeeping adds at most two writes per new
  installation per day; rate limiting adds three upserts per batch.
- **Firebase Auth Spark:** unlimited email/password sign-ins; the admin account
  signs in rarely.
- **App Check:** free; subject to Google API quotas (far above this usage).
- **Practical ceiling:** a few thousand installations/day. At roughly 10 events
  per installation, 2,000 installs/day ≈ 20k events/day ≈ 25k–40k D1 writes/day.
  Around 20k installs/day the 100k writes/day free limit is exceeded. There is
  no way to raise it without a paid plan.
- If Workers Free CPU becomes tight, the target is the App Check verification
  call (network wait, not CPU) and D1 batches; enabling Workers Logs or
  increasing retention is not required for the pipeline to work.

---

## 7. What cannot be delivered under these constraints

- **Firebase Cloud Functions** deployment (requires Blaze). Replaced by this
  Worker.
- **Firestore as the metrics store** (not needed; D1 replaces it).
- Unbounded scale on free tiers. Above the limits in §6, the pipeline will start
  returning 429/500 or D1 will error; events stay queued on the device.
- Per-person analytics, completion rates, abandonment, crash/ANR reporting —
  excluded by design, not by billing.

## 8. Operations

| Situation | Action |
|---|---|
| Password change | Firebase Console → user → Reset password; update Bitwarden |
| Person leaves | Rotate password and delete/recreate the user; run `set-admin-claim --remove` for the old account |
| Lost device | Rotate password; the dashboard needs a fresh sign-in after sign-out |
| Revoke Worker access | `wrangler secret delete GOOGLE_SERVICE_ACCOUNT`, then redeploy with a new key |
| D1 backup | `npx wrangler d1 export gamebox-analytics --remote --output backup.sql` |
| Rebuild a day | local: `npx wrangler d1 execute ... --command "..."` is read-only; run `wrangler dev` and trigger `scheduled`, or re-run rollup SQL manually |
