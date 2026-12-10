/**
 * Server-side identity checks.
 *
 * TWO INDEPENDENT CHECKS:
 *   1. Ingestion needs a Firebase App Check token that Google itself confirms.
 *      The token is minted by Play Integrity (release) or the debug provider.
 *   2. Admin reads need a Firebase ID token whose `admin` custom claim is true.
 *      The token is verified with Google's Identity Toolkit, not decoded locally.
 *
 * Both checks are free on the Firebase Spark plan. Neither can be satisfied by
 * editing the APK: the private key that signs the App Check verdict and the
 * user record behind the custom claim live in Google's cloud, not on the phone.
 *
 * LOCAL_TEST_MODE exists so the Worker can be exercised against a local D1
 * database without a cloud project. It is honoured ONLY for localhost requests,
 * so setting it on a deployed Worker does nothing.
 */

const TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token";
const APPCHECK_SCOPE = "https://www.googleapis.com/auth/cloud-platform";

let cachedAccessToken = null;
let cachedAccessTokenExpiry = 0;

function isLocalRequest(request) {
  try {
    const host = new URL(request.url).hostname;
    return host === "localhost" || host === "127.0.0.1" || host === "::1";
  } catch {
    return false;
  }
}

export function localTestMode(request, env) {
  return env.LOCAL_TEST_MODE === "true" && isLocalRequest(request);
}

function base64url(bytes) {
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function base64urlJson(value) {
  return base64url(new TextEncoder().encode(JSON.stringify(value)));
}

function pemToPkcs8(pem) {
  const body = pem
    .replace(/-----BEGIN PRIVATE KEY-----/, "")
    .replace(/-----END PRIVATE KEY-----/, "")
    .replace(/\s+/g, "");
  const raw = atob(body);
  const bytes = new Uint8Array(raw.length);
  for (let i = 0; i < raw.length; i += 1) bytes[i] = raw.charCodeAt(i);
  return bytes;
}

async function signJwt(signingInput, privateKeyPem) {
  const key = await crypto.subtle.importKey(
    "pkcs8",
    pemToPkcs8(privateKeyPem),
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const signature = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5",
    key,
    new TextEncoder().encode(signingInput)
  );
  return base64url(new Uint8Array(signature));
}

function serviceAccount(env) {
  if (!env.GOOGLE_SERVICE_ACCOUNT) {
    throw new Error("[SERVICE_ACCOUNT_MISSING] GOOGLE_SERVICE_ACCOUNT secret is not set");
  }
  try {
    return JSON.parse(env.GOOGLE_SERVICE_ACCOUNT);
  } catch {
    // The secret must be the key file's JSON verbatim: no re-escaping, no
    // surrounding quotes, no trailing newline after the closing brace.
    throw new Error("GOOGLE_SERVICE_ACCOUNT is not valid JSON");
  }
}

/**
 * OAuth access token for the App Check verification API, cached until shortly
 * before expiry (max ~4 RSA signatures per hour per Worker instance).
 */
async function googleAccessToken(env) {
  const now = Math.floor(Date.now() / 1000);
  if (cachedAccessToken && cachedAccessTokenExpiry - 120 > now) {
    return cachedAccessToken;
  }

  const sa = serviceAccount(env);
  const header = base64urlJson({ alg: "RS256", typ: "JWT" });
  const claims = base64urlJson({
    iss: sa.client_email,
    scope: APPCHECK_SCOPE,
    aud: TOKEN_ENDPOINT,
    iat: now,
    exp: now + 3600,
  });
  const signature = await signJwt(`${header}.${claims}`, sa.private_key);

  const response = await fetch(TOKEN_ENDPOINT, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion: `${header}.${claims}.${signature}`,
    }),
  });
  // Read raw text first (stream can only be consumed once)
  const rawText = await response.text().catch(() => "<unreadable>");
  if (!response.ok) {
    throw new Error(`[OAUTH_HTTP_${response.status}] ${rawText.slice(0, 500)}`);
  }
  let payload;
  try {
    payload = JSON.parse(rawText);
  } catch (e) {
    throw new Error(`[OAUTH_JSON_PARSE_FAILED] rawText.length=${rawText.length} first500=${rawText.slice(0, 500)}`);
  }
  cachedAccessToken = payload.access_token;
  cachedAccessTokenExpiry = now + (payload.expires_in || 3600);
  return cachedAccessToken;
}

/**
 * @returns {{ok: true} | {ok: false, status: number, reason: string}}
 */
export async function verifyAppCheck(request, env) {
  if (localTestMode(request, env)) return { ok: true };

  const token = request.headers.get("X-Firebase-AppCheck");
  if (!token || token.length > 4096) {
    return { ok: false, status: 401, reason: "missing App Check token" };
  }

  let access;
  try {
    access = await googleAccessToken(env);
  } catch (e) {
    return { ok: false, status: 503, reason: `App Check verifier unavailable: ${e.message}` };
  }

  // Official Firebase App Check REST API v1beta:
  // POST https://firebaseappcheck.googleapis.com/v1beta/projects/{project}:verifyAppCheckToken
  // Body: {"appCheckToken": "..."}
  const url =
    `https://firebaseappcheck.googleapis.com/v1beta/projects/${env.FIREBASE_PROJECT_NUMBER}:verifyAppCheckToken`;

  let response;
  try {
    response = await fetch(url, {
      method: "POST",
      headers: {
        Authorization: `Bearer ${access}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({ appCheckToken: token }),
    });
  } catch (e) {
    return { ok: false, status: 503, reason: `App Check unavailable (fetch): ${e.message}` };
  }

  // 200 (fresh or `alreadyConsumed`) is accepted. Retries must be safe:
  // the App Check token may already have been consumed by an earlier attempt
  // whose response was lost. Write deduplication makes the replay harmless.
  if (!response.ok) {
    // 403 PERMISSION_DENIED here means the string is not a real App Check
    // token (registered debug *secrets* are UUIDs, not tokens). A 401 means the
    // OAuth access token was rejected. The body is Google's, so it is safe to
    // surface a truncated copy.
    const rawText = await response.text().catch(() => "<unreadable>");
    return {
      ok: false,
      status: 401,
      reason: `App Check rejected (${response.status}): ${rawText.slice(0, 300)}`
    };
  }

  // Verify the response is valid JSON before returning
  try {
    await response.json();
  } catch (e) {
    return { ok: false, status: 503, reason: `App Check unavailable (parse): ${e.message}` };
  }

  return { ok: true };
}

/**
 * @returns {{ok: true, email: string} | {ok: false, status: number, reason: string}}
 */
export async function requireAdmin(request, env) {
  if (localTestMode(request, env)) return { ok: true, email: "local-test" };

  const header = request.headers.get("Authorization") || "";
  const match = /^Bearer (.{20,4096})$/.exec(header);
  if (!match) return { ok: false, status: 401, reason: "missing bearer token" };

  try {
    const url = `https://identitytoolkit.googleapis.com/v1/accounts:lookup?key=${env.FIREBASE_API_KEY}`;
    const response = await fetch(url, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ idToken: match[1] }),
    });
    if (!response.ok) {
      return { ok: false, status: 401, reason: "invalid Firebase ID token" };
    }
    const payload = await response.json();
    const user = payload.users && payload.users[0];
    if (!user || !user.localId) {
      return { ok: false, status: 401, reason: "unknown Firebase user" };
    }

    let claims = {};
    try {
      claims = user.customAttributes ? JSON.parse(user.customAttributes) : {};
    } catch {
      claims = {};
    }
    if (claims.admin !== true) {
      return { ok: false, status: 403, reason: "not an admin" };
    }
    // Defence in depth: the claim is authoritative, but only the configured
    // shared account may use it.
    if (env.ADMIN_EMAIL && user.email && user.email !== env.ADMIN_EMAIL) {
      return { ok: false, status: 403, reason: "wrong admin account" };
    }
    return { ok: true, email: user.email || "" };
  } catch (error) {
    return { ok: false, status: 503, reason: `identity lookup failed: ${error.message}` };
  }
}
