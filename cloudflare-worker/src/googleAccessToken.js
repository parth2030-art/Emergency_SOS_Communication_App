import { ApiError } from "./validators.js";

const GOOGLE_TOKEN_URL = "https://oauth2.googleapis.com/token";
const SCOPES = [
  "https://www.googleapis.com/auth/firebase.database",
  "https://www.googleapis.com/auth/userinfo.email",
  "https://www.googleapis.com/auth/firebase.messaging",
].join(" ");

let cachedToken = null;
let cachedTokenExpiresAt = 0;

function uint8ArrayToBase64Url(bytes) {
  let binary = "";
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function jsonToBase64Url(obj) {
  return uint8ArrayToBase64Url(new TextEncoder().encode(JSON.stringify(obj)));
}

function pemPrivateKeyToArrayBuffer(pem) {
  const base64 = pem
    .replace(/\\n/g, "\n")
    .replace(/-----BEGIN PRIVATE KEY-----/g, "")
    .replace(/-----END PRIVATE KEY-----/g, "")
    .replace(/\s+/g, "");
  const binary = atob(base64);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes.buffer;
}

export function resetAccessTokenCacheForTesting() {
  cachedToken = null;
  cachedTokenExpiresAt = 0;
}

const defaultFetch = (input, init) => globalThis.fetch(input, init);

/**
 * Mints and caches a short-lived Google OAuth2 access token from the encrypted
 * `FIREBASE_SERVICE_ACCOUNT_JSON` Worker secret using Web Crypto RS256 signing.
 */
export async function getGoogleAccessToken(env, fetchImpl = defaultFetch) {
  const now = Date.now();
  if (cachedToken && now < cachedTokenExpiresAt) {
    return cachedToken;
  }

  if (!env.FIREBASE_SERVICE_ACCOUNT_JSON) {
    throw new ApiError(500, "server-misconfigured", "FIREBASE_SERVICE_ACCOUNT_JSON secret is not configured.");
  }

  let sa;
  try {
    sa = JSON.parse(env.FIREBASE_SERVICE_ACCOUNT_JSON);
  } catch {
    throw new ApiError(500, "server-misconfigured", "FIREBASE_SERVICE_ACCOUNT_JSON is not valid JSON.");
  }

  if (!sa.client_email || !sa.private_key) {
    throw new ApiError(500, "server-misconfigured", "Service account JSON missing client_email or private_key.");
  }

  const iat = Math.floor(now / 1000);
  const exp = iat + 3600;
  const headerB64 = jsonToBase64Url({ alg: "RS256", typ: "JWT" });
  const claimB64 = jsonToBase64Url({
    iss: sa.client_email,
    scope: SCOPES,
    aud: GOOGLE_TOKEN_URL,
    iat,
    exp,
  });

  const signingInput = `${headerB64}.${claimB64}`;
  const pkcs8 = pemPrivateKeyToArrayBuffer(sa.private_key);
  const key = await crypto.subtle.importKey(
    "pkcs8",
    pkcs8,
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"]
  );

  const signatureBuffer = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5",
    key,
    new TextEncoder().encode(signingInput)
  );
  const assertion = `${signingInput}.${uint8ArrayToBase64Url(new Uint8Array(signatureBuffer))}`;

  const resp = await fetchImpl(GOOGLE_TOKEN_URL, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion,
    }).toString(),
  });

  if (!resp.ok) {
    const errText = await resp.text().catch(() => "");
    throw new ApiError(502, "oauth-error", `Failed to obtain Google OAuth token (${resp.status}): ${errText}`);
  }

  const data = await resp.json();
  if (!data.access_token) {
    throw new ApiError(502, "oauth-error", "Google OAuth response missing access_token.");
  }

  cachedToken = data.access_token;
  cachedTokenExpiresAt = now + Math.max(60, Number(data.expires_in || 3600) - 60) * 1000;
  return cachedToken;
}
