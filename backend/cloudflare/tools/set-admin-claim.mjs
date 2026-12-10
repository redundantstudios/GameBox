#!/usr/bin/env node
/**
 * Grants (or revokes) the Firebase custom claim that the Worker requires for
 * dashboard reads.
 *
 * This is FREE on the Spark plan: it talks to Google's REST APIs directly with
 * a service-account key, so no Cloud Functions and no Blaze billing are needed.
 *
 * Usage:
 *   node tools/set-admin-claim.mjs <service-account.json> <admin-email>
 *   node tools/set-admin-claim.mjs <service-account.json> <admin-email> --remove
 *
 * The service-account key must never be committed. Delete the local copy when
 * you are done, or keep it outside the repository.
 */

import { readFileSync } from "node:fs";
import { createSign } from "node:crypto";

const [serviceAccountPath, email, flag] = process.argv.slice(2);
if (!serviceAccountPath || !email) {
  console.error("usage: node tools/set-admin-claim.mjs <service-account.json> <admin-email> [--remove]");
  process.exit(2);
}
const remove = flag === "--remove";

const serviceAccount = JSON.parse(readFileSync(serviceAccountPath, "utf8"));

function base64url(value) {
  return Buffer.from(value).toString("base64")
    .replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function signedJwt() {
  const now = Math.floor(Date.now() / 1000);
  const header = base64url(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const claims = base64url(JSON.stringify({
    iss: serviceAccount.client_email,
    scope: "https://www.googleapis.com/auth/cloud-platform",
    aud: "https://oauth2.googleapis.com/token",
    iat: now,
    exp: now + 3600,
  }));
  const signer = createSign("RSA-SHA256");
  signer.update(`${header}.${claims}`);
  const signature = signer.sign(serviceAccount.private_key);
  return `${header}.${claims}.${base64url(signature)}`;
}

async function accessToken() {
  const response = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion: signedJwt(),
    }),
  });
  if (!response.ok) {
    const detail = await response.text().catch(() => "");
    throw new Error(`token exchange failed (${response.status}): ${detail.slice(0, 300)}`);
  }
  return (await response.json()).access_token;
}

async function lookup(email, token) {
  const project = serviceAccount.project_id;
  const response = await fetch(
    `https://identitytoolkit.googleapis.com/v1/projects/${project}/accounts:lookup`,
    {
      method: "POST",
      headers: {
        Authorization: `Bearer ${token}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({ email: [email] }),
    }
  );
  if (!response.ok) throw new Error(`lookup failed (${response.status})`);
  const payload = await response.json();
  const user = payload.users && payload.users[0];
  if (!user) throw new Error(`no Firebase Auth user for ${email}`);
  return user.localId;
}

async function update(localId, token) {
  const project = serviceAccount.project_id;
  const response = await fetch(
    `https://identitytoolkit.googleapis.com/v1/projects/${project}/accounts:update`,
    {
      method: "POST",
      headers: {
        Authorization: `Bearer ${token}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({
        localId,
        customAttributes: remove ? null : JSON.stringify({ admin: true }),
      }),
    }
  );
  if (!response.ok) throw new Error(`update failed (${response.status})`);
}

const token = await accessToken();
const uid = await lookup(email, token);
await update(uid, token);
console.log(
  remove
    ? `Removed admin claim from ${email} (uid ${uid}). Existing sessions keep it until their token expires; revoke refresh tokens if needed.`
    : `Granted admin claim to ${email} (uid ${uid}). Sign out and in again on the device.`
);
