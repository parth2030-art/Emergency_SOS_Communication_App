import { ApiError } from "./validators.js";

const FIREBASE_CERTS_URL =
  "https://www.googleapis.com/robot/v1/metadata/x509/securetoken@system.gserviceaccount.com";

let cachedCerts = null;
let cachedCertsExpiresAt = 0;

function base64UrlToUint8Array(base64Url) {
  const padded = base64Url.replace(/-/g, "+").replace(/_/g, "/").padEnd(Math.ceil(base64Url.length / 4) * 4, "=");
  const binary = atob(padded);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

function decodeJsonSegment(base64Url) {
  const bytes = base64UrlToUint8Array(base64Url);
  return JSON.parse(new TextDecoder().decode(bytes));
}

function pemToArrayBuffer(pem) {
  const base64 = pem
    .replace(/-----BEGIN [A-Z ]+-----/g, "")
    .replace(/-----END [A-Z ]+-----/g, "")
    .replace(/\s+/g, "");
  const binary = atob(base64);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes.buffer;
}

/**
 * Extracts SubjectPublicKeyInfo (SPKI) from an X.509 PEM certificate
 * so Web Crypto can import it with `importKey("spki", ...)`.
 */
function extractSpkiFromX509Cert(certDerBuffer) {
  const bytes = new Uint8Array(certDerBuffer);

  function readLength(offset) {
    let len = bytes[offset];
    if ((len & 0x80) === 0) {
      return { length: len, nextOffset: offset + 1 };
    }
    const numBytes = len & 0x7f;
    let total = 0;
    for (let i = 0; i < numBytes; i++) {
      total = (total << 8) | bytes[offset + 1 + i];
    }
    return { length: total, nextOffset: offset + 1 + numBytes };
  }

  function readTlv(offset) {
    const tag = bytes[offset];
    const { length, nextOffset } = readLength(offset + 1);
    return {
      tag,
      start: offset,
      contentStart: nextOffset,
      end: nextOffset + length,
    };
  }

  // Certificate ::= SEQUENCE { tbsCertificate, signatureAlgorithm, signatureValue }
  const certSeq = readTlv(0);
  const tbsSeq = readTlv(certSeq.contentStart);

  // Inside tbsCertificate:
  // [0] EXPLICIT version (optional, tag 0xA0), serialNumber, signature, issuer, validity, subject, subjectPublicKeyInfo
  let cursor = tbsSeq.contentStart;
  const first = readTlv(cursor);
  if (first.tag === 0xa0) {
    cursor = first.end; // skip version
  }
  // Skip serialNumber, signature, issuer, validity, subject (5 TLVs)
  for (let i = 0; i < 5; i++) {
    const tlv = readTlv(cursor);
    cursor = tlv.end;
  }
  const spki = readTlv(cursor);
  return bytes.slice(spki.start, spki.end).buffer;
}

const defaultFetch = (input, init) => globalThis.fetch(input, init);

async function getGooglePublicCerts(fetchImpl = defaultFetch) {
  const now = Date.now();
  if (cachedCerts && now < cachedCertsExpiresAt) {
    return cachedCerts;
  }

  const resp = await fetchImpl(FIREBASE_CERTS_URL);
  if (!resp.ok) {
    throw new ApiError(503, "auth-certs-unavailable", "Unable to fetch Firebase verification certificates.");
  }

  const cacheControl = resp.headers.get("cache-control") || "";
  const maxAgeMatch = cacheControl.match(/max-age=(\d+)/i);
  const maxAgeSec = maxAgeMatch ? Number(maxAgeMatch[1]) : 3600;

  cachedCerts = await resp.json();
  cachedCertsExpiresAt = now + Math.max(60, maxAgeSec) * 1000;
  return cachedCerts;
}

export function resetCertCacheForTesting() {
  cachedCerts = null;
  cachedCertsExpiresAt = 0;
}

/**
 * Verifies a Firebase Auth ID token (RS256) against Google's public certificates
 * or an injected key resolver for unit testing.
 */
export async function verifyFirebaseIdToken(idToken, projectId, options = {}) {
  if (!idToken || typeof idToken !== "string") {
    throw new ApiError(401, "unauthenticated", "Missing Firebase ID token.");
  }

  const parts = idToken.split(".");
  if (parts.length !== 3) {
    throw new ApiError(401, "unauthenticated", "Malformed Firebase ID token.");
  }

  let header;
  let payload;
  try {
    header = decodeJsonSegment(parts[0]);
    payload = decodeJsonSegment(parts[1]);
  } catch {
    throw new ApiError(401, "unauthenticated", "Invalid Firebase ID token encoding.");
  }

  if (header.alg !== "RS256" || !header.kid) {
    throw new ApiError(401, "unauthenticated", "Unsupported Firebase ID token algorithm.");
  }

  const nowSec = Math.floor((options.nowMs ?? Date.now()) / 1000);
  const expectedIssuer = `https://securetoken.google.com/${projectId}`;

  if (payload.aud !== projectId) {
    throw new ApiError(401, "unauthenticated", "Firebase ID token audience mismatch.");
  }
  if (payload.iss !== expectedIssuer) {
    throw new ApiError(401, "unauthenticated", "Firebase ID token issuer mismatch.");
  }
  if (typeof payload.exp !== "number" || payload.exp <= nowSec) {
    throw new ApiError(401, "unauthenticated", "Firebase ID token has expired.");
  }
  if (typeof payload.iat !== "number" || payload.iat > nowSec + 300) {
    throw new ApiError(401, "unauthenticated", "Firebase ID token issued-at time is invalid.");
  }
  if (typeof payload.auth_time === "number" && payload.auth_time > nowSec + 300) {
    throw new ApiError(401, "unauthenticated", "Firebase ID token auth_time is invalid.");
  }
  if (typeof payload.sub !== "string" || !payload.sub.trim() || payload.sub.length > 128) {
    throw new ApiError(401, "unauthenticated", "Firebase ID token subject (uid) is invalid.");
  }

  let cryptoKey = options.publicKeyOverride || null;
  if (!cryptoKey) {
    const certs = await getGooglePublicCerts(options.fetchImpl);
    const pem = certs[header.kid];
    if (!pem) {
      throw new ApiError(401, "unauthenticated", "Firebase ID token key ID not recognized.");
    }
    const certDer = pemToArrayBuffer(pem);
    const spkiDer = extractSpkiFromX509Cert(certDer);
    cryptoKey = await crypto.subtle.importKey(
      "spki",
      spkiDer,
      { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
      false,
      ["verify"]
    );
  }

  const signedBytes = new TextEncoder().encode(`${parts[0]}.${parts[1]}`);
  const signatureBytes = base64UrlToUint8Array(parts[2]);

  const valid = await crypto.subtle.verify(
    "RSASSA-PKCS1-v1_5",
    cryptoKey,
    signatureBytes,
    signedBytes
  );

  if (!valid) {
    throw new ApiError(401, "unauthenticated", "Firebase ID token signature verification failed.");
  }

  return {
    uid: payload.sub,
    claims: payload,
  };
}
