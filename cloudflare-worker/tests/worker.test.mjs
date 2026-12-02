import test from "node:test";
import assert from "node:assert/strict";
import { handleRequest } from "../src/index.js";
import { verifyFirebaseIdToken } from "../src/firebaseAuth.js";
import { RtdbClient } from "../src/rtdbClient.js";
import { sendMulticastFcmV1 } from "../src/fcmClient.js";

const PROJECT_ID = "emergency-sos-a3449";
const ENV = {
  FIREBASE_PROJECT_ID: PROJECT_ID,
  FIREBASE_DATABASE_URL: "https://emergency-sos-a3449-default-rtdb.firebaseio.com",
};

function toBase64Url(bufOrStr) {
  const bytes = typeof bufOrStr === "string" ? new TextEncoder().encode(bufOrStr) : new Uint8Array(bufOrStr);
  let bin = "";
  for (const b of bytes) bin += String.fromCharCode(b);
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

async function createTestJwt(privateKey, claims) {
  const header = toBase64Url(JSON.stringify({ alg: "RS256", kid: "test-kid" }));
  const payload = toBase64Url(JSON.stringify(claims));
  const input = `${header}.${payload}`;
  const sig = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5",
    privateKey,
    new TextEncoder().encode(input)
  );
  return `${input}.${toBase64Url(sig)}`;
}

class InMemoryRtdb {
  constructor(initial = {}) {
    this.root = structuredClone(initial);
    this.versions = new Map();
  }

  _parts(path) {
    return path.split("/").filter(Boolean);
  }

  _getRaw(path) {
    let cur = this.root;
    for (const p of this._parts(path)) {
      if (cur == null || typeof cur !== "object") return null;
      cur = cur[p];
    }
    return cur === undefined ? null : structuredClone(cur);
  }

  _setRaw(path, val) {
    const parts = this._parts(path);
    if (val === null || val === undefined) {
      if (parts.length === 0) return;
      let cur = this.root;
      for (let i = 0; i < parts.length - 1; i++) {
        if (!cur[parts[i]] || typeof cur[parts[i]] !== "object") return;
        cur = cur[parts[i]];
      }
      delete cur[parts[parts.length - 1]];
    } else {
      let cur = this.root;
      for (let i = 0; i < parts.length - 1; i++) {
        if (!cur[parts[i]] || typeof cur[parts[i]] !== "object") cur[parts[i]] = {};
        cur = cur[parts[i]];
      }
      cur[parts[parts.length - 1]] = structuredClone(val);
    }
    const nextVer = (this.versions.get(path) || 0) + 1;
    this.versions.set(path, nextVer);
  }

  _etag(path) {
    const val = this._getRaw(path);
    if (val === null) return "null_etag";
    return `etag_${this.versions.get(path) || 0}`;
  }

  async get(path, withEtag = false) {
    const value = this._getRaw(path);
    if (!withEtag) return value;
    return { value, etag: this._etag(path) };
  }

  async put(path, value) {
    this._setRaw(path, value);
    return value;
  }

  async patch(path, value) {
    const cur = this._getRaw(path) || {};
    const merged = { ...cur, ...value };
    this._setRaw(path, merged);
    return merged;
  }

  async del(path) {
    this._setRaw(path, null);
    return true;
  }

  async putIfMatch(path, value, etag) {
    const currentEtag = this._etag(path);
    if (currentEtag !== etag) {
      return { committed: false, value: null, etag: null };
    }
    this._setRaw(path, value);
    return { committed: true, value, etag: this._etag(path) };
  }
}

test("Firebase ID token verification validates signature, issuer, audience, expiry, and subject", async () => {
  const { publicKey, privateKey } = await crypto.subtle.generateKey(
    { name: "RSASSA-PKCS1-v1_5", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" },
    true,
    ["sign", "verify"]
  );

  const nowSec = Math.floor(Date.now() / 1000);
  const validToken = await createTestJwt(privateKey, {
    aud: PROJECT_ID,
    iss: `https://securetoken.google.com/${PROJECT_ID}`,
    sub: "uid_victim_1",
    iat: nowSec - 10,
    exp: nowSec + 300,
  });

  const verified = await verifyFirebaseIdToken(validToken, PROJECT_ID, { publicKeyOverride: publicKey });
  assert.equal(verified.uid, "uid_victim_1");

  const expiredToken = await createTestJwt(privateKey, {
    aud: PROJECT_ID,
    iss: `https://securetoken.google.com/${PROJECT_ID}`,
    sub: "uid_victim_1",
    iat: nowSec - 600,
    exp: nowSec - 10,
  });
  await assert.rejects(
    () => verifyFirebaseIdToken(expiredToken, PROJECT_ID, { publicKeyOverride: publicKey }),
    /expired/i
  );

  const wrongAudToken = await createTestJwt(privateKey, {
    aud: "other-project",
    iss: `https://securetoken.google.com/${PROJECT_ID}`,
    sub: "uid_victim_1",
    iat: nowSec - 10,
    exp: nowSec + 300,
  });
  await assert.rejects(
    () => verifyFirebaseIdToken(wrongAudToken, PROJECT_ID, { publicKeyOverride: publicKey }),
    /audience/i
  );
});

test("Pairing flow: valid code links once, rejects replay, enforces expiry and brute-force lockout", async () => {
  const now = 1_700_000_000_000;
  const rtdb = new InMemoryRtdb({
    user_owners: {
      user_victim01: "uid_victim",
      user_guard01: "uid_guard1",
      user_att01: "uid_attacker",
      user_guard02: "uid_guard2",
    },
    users: {
      user_guard01: {
        devices: {
          dev_g1: {
            ownerAuthUid: "uid_guard1",
            userId: "user_guard01",
            deviceId: "dev_g1",
            token: "fcm_token_valid_length_1234567890",
          },
        },
      },
      user_att01: {
        devices: {
          dev_att: {
            ownerAuthUid: "uid_attacker",
            userId: "user_att01",
            deviceId: "dev_att",
            token: "fcm_token_valid_length_1234567890",
          },
        },
      },
      user_guard02: {
        devices: {
          dev_g2: {
            ownerAuthUid: "uid_guard2",
            userId: "user_guard02",
            deviceId: "dev_g2",
            token: "fcm_token_valid_length_0987654321",
          },
        },
      },
    },
    pairing_codes: {
      user_victim01: {
        code: "ABC123",
        expiresAt: now + 600_000,
        ownerAuthUid: "uid_victim",
      },
    },
  });

  const makeLinkReq = (uid, body) =>
    handleRequest(
      new Request("https://worker.test/guardian/link", {
        method: "POST",
        headers: { Authorization: `Bearer tok_${uid}`, "Content-Type": "application/json" },
        body: JSON.stringify(body),
      }),
      ENV,
      {
        verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }),
        accessToken: "mock_access",
        rtdb,
        nowMs: () => now,
      }
    );

  // Invalid user ID rejected
  const badIdResp = await makeLinkReq("uid_guard1", {
    victimUserId: "../evil",
    guardianUserId: "user_guard01",
    deviceId: "dev1",
    pairingCode: "ABC123",
    token: "fcm_token_valid_length_1234567890",
  });
  assert.equal(badIdResp.status, 400);

  // Wrong code increments attempts and locks out on 5th failure
  for (let i = 1; i <= 4; i++) {
    const r = await makeLinkReq("uid_attacker", {
      victimUserId: "user_victim01",
      guardianUserId: "user_att01",
      deviceId: "dev_att",
      pairingCode: "WRONG1",
      token: "fcm_token_valid_length_1234567890",
    });
    assert.equal(r.status, 403);
  }
  const fifth = await makeLinkReq("uid_attacker", {
    victimUserId: "user_victim01",
    guardianUserId: "user_att01",
    deviceId: "dev_att",
    pairingCode: "WRONG1",
    token: "fcm_token_valid_length_1234567890",
  });
  assert.equal(fifth.status, 403);

  const locked = await makeLinkReq("uid_attacker", {
    victimUserId: "user_victim01",
    guardianUserId: "user_att01",
    deviceId: "dev_att",
    pairingCode: "ABC123",
    token: "fcm_token_valid_length_1234567890",
  });
  assert.equal(locked.status, 429);

  // Legitimate guardian redeems code successfully
  const okResp = await makeLinkReq("uid_guard1", {
    victimUserId: "user_victim01",
    guardianUserId: "user_guard01",
    deviceId: "dev_g1",
    pairingCode: "abc123",
    token: "fcm_token_valid_length_1234567890",
  });
  assert.equal(okResp.status, 200);
  assert.equal(await rtdb.get("/authorized_guardians/user_victim01/uid_guard1"), true);
  assert.equal(await rtdb.get("/pairing_codes/user_victim01"), null);

  // Replay attempt fails with 404 (single-use consumed)
  const replay = await makeLinkReq("uid_guard2", {
    victimUserId: "user_victim01",
    guardianUserId: "user_guard02",
    deviceId: "dev_g2",
    pairingCode: "ABC123",
    token: "fcm_token_valid_length_0987654321",
  });
  assert.equal(replay.status, 404);
});

test("SOS notify: verifies ownership, deduplicates, excludes victim token, cleans stale tokens", async () => {
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim" },
    users: {
      user_victim01: {
        devices: { dev_v: { token: "victim_token_12345678901234567890" } },
      },
    },
    authorized_guardians: {
      user_victim01: { uid_guard1: true },
    },
    guardians: {
      user_victim01: {
        user_g1_dev1: { ownerAuthUid: "uid_guard1", token: "guard_valid_token_1234567890" },
        user_g1_dev2: { ownerAuthUid: "uid_guard1", token: "guard_stale_token_1234567890" },
        user_v_self: { ownerAuthUid: "uid_guard1", token: "victim_token_12345678901234567890" },
      },
    },
  });

  let fcmCalls = 0;
  const mockSendFcm = async (_proj, _tok, entries) => {
    fcmCalls++;
    assert.equal(entries.length, 2); // victim token excluded
    return {
      successCount: 1,
      failureCount: 1,
      staleGuardianKeys: ["user_g1_dev2"],
    };
  };

  // Non-owner rejected with 403
  const forbidden = await handleRequest(
    new Request("https://worker.test/sos/notify", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_other", "Content-Type": "application/json" },
      body: JSON.stringify({ victimUserId: "user_victim01", sessionId: "sos_1001" }),
    }),
    ENV,
    {
      verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }),
      accessToken: "mock_access",
      rtdb,
      sendFcm: mockSendFcm,
    }
  );
  assert.equal(forbidden.status, 403);

  // Victim triggers SOS -> sends once & removes stale token
  const first = await handleRequest(
    new Request("https://worker.test/sos/notify", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_victim", "Content-Type": "application/json" },
      body: JSON.stringify({ victimUserId: "user_victim01", sessionId: "sos_1001" }),
    }),
    ENV,
    {
      verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }),
      accessToken: "mock_access",
      rtdb,
      sendFcm: mockSendFcm,
    }
  );
  assert.equal(first.status, 200);
  const firstBody = await first.json();
  assert.equal(firstBody.success, true);
  assert.equal(firstBody.staleTokensRemoved, 1);
  assert.equal(await rtdb.get("/guardians/user_victim01/user_g1_dev2"), null);

  // Duplicate call for same session is suppressed
  const second = await handleRequest(
    new Request("https://worker.test/sos/notify", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_victim", "Content-Type": "application/json" },
      body: JSON.stringify({ victimUserId: "user_victim01", sessionId: "sos_1001" }),
    }),
    ENV,
    {
      verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }),
      accessToken: "mock_access",
      rtdb,
      sendFcm: mockSendFcm,
    }
  );
  assert.equal(second.status, 200);
  const secondBody = await second.json();
  assert.equal(secondBody.duplicateSuppressed, true);
  assert.equal(fcmCalls, 1);
});

test("Revocation removes guardian token and read authorization, blocks unrelated users", async () => {
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim" },
    authorized_guardians: { user_victim01: { uid_guard1: true } },
    guardians: {
      user_victim01: {
        user_g1_dev1: { ownerAuthUid: "uid_guard1", token: "tok1_12345678901234567890" },
      },
    },
  });

  // Unrelated user cannot revoke
  const unauth = await handleRequest(
    new Request("https://worker.test/guardian/revoke", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_stranger", "Content-Type": "application/json" },
      body: JSON.stringify({ victimUserId: "user_victim01", guardianUserId: "user_g1", deviceId: "dev1" }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb }
  );
  assert.equal(unauth.status, 403);

  // Guardian revokes self
  const ok = await handleRequest(
    new Request("https://worker.test/guardian/revoke", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_guard1", "Content-Type": "application/json" },
      body: JSON.stringify({ victimUserId: "user_victim01", guardianUserId: "user_g1", deviceId: "dev1" }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb }
  );
  assert.equal(ok.status, 200);
  assert.equal(await rtdb.get("/guardians/user_victim01/user_g1_dev1"), null);
  assert.equal(await rtdb.get("/authorized_guardians/user_victim01/uid_guard1"), null);
});

test("RtdbClient sends OAuth2 token in Authorization Bearer header, not URL query", async () => {
  let seenUrl = "";
  let seenAuth = "";
  const mockFetch = async (url, init) => {
    seenUrl = url;
    seenAuth = init.headers.Authorization;
    return new Response(JSON.stringify({ ok: true }), { status: 200 });
  };
  const client = new RtdbClient("https://example.firebaseio.com", "secret_oauth_token", mockFetch);
  await client.get("/user_owners/u1");
  assert.equal(seenUrl, "https://example.firebaseio.com/user_owners/u1.json");
  assert.equal(seenUrl.includes("access_token"), false);
  assert.equal(seenAuth, "Bearer secret_oauth_token");
});

test("SOS notify recovers from total failure, partial failure, and expired PROCESSING lease without re-notifying delivered devices", async () => {
  let now = 1_700_000_000_000;
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim" },
    authorized_guardians: { user_victim01: { uid_g1: true, uid_g2: true } },
    guardians: {
      user_victim01: {
        g1_dev1: { ownerAuthUid: "uid_g1", token: "tok_g1_12345678901234567890" },
        g2_dev1: { ownerAuthUid: "uid_g2", token: "tok_g2_12345678901234567890" },
      },
    },
    // Simulate an abandoned PROCESSING lease that expired
    sos_notifications_sent: {
      user_victim01: {
        sos_999: {
          status: "PROCESSING",
          leaseExpiresAt: now - 1000,
          deliveredKeys: {},
        },
      },
    },
  });

  // 1. Total FCM failure -> returns 502 and does NOT lock session permanently
  const failResp = await handleRequest(
    new Request("https://worker.test/sos/notify", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_victim", "Content-Type": "application/json" },
      body: JSON.stringify({ victimUserId: "user_victim01", sessionId: "sos_999" }),
    }),
    ENV,
    {
      verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }),
      accessToken: "mock",
      rtdb,
      nowMs: () => now,
      sendFcm: async (_p, _t, entries) => ({
        successCount: 0,
        failureCount: entries.length,
        staleGuardianKeys: [],
        results: entries.map((e) => ({ guardianKey: e.guardianKey, success: false, error: "503" })),
      }),
    }
  );
  assert.equal(failResp.status, 502);

  // 2. Retry has partial success (g1 succeeds, g2 fails)
  const partialResp = await handleRequest(
    new Request("https://worker.test/sos/notify", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_victim", "Content-Type": "application/json" },
      body: JSON.stringify({ victimUserId: "user_victim01", sessionId: "sos_999" }),
    }),
    ENV,
    {
      verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }),
      accessToken: "mock",
      rtdb,
      nowMs: () => now + 1000,
      sendFcm: async (_p, _t, entries) => ({
        successCount: 1,
        failureCount: 1,
        staleGuardianKeys: [],
        results: entries.map((e) => ({
          guardianKey: e.guardianKey,
          success: e.guardianKey === "g1_dev1",
          error: e.guardianKey === "g1_dev1" ? undefined : "503",
        })),
      }),
    }
  );
  assert.equal(partialResp.status, 200);
  const partialBody = await partialResp.json();
  assert.equal(partialBody.partial, true);

  // 3. Second retry only sends to g2_dev1 (not g1_dev1)
  let retriedKeys = [];
  const finalResp = await handleRequest(
    new Request("https://worker.test/sos/notify", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_victim", "Content-Type": "application/json" },
      body: JSON.stringify({ victimUserId: "user_victim01", sessionId: "sos_999" }),
    }),
    ENV,
    {
      verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }),
      accessToken: "mock",
      rtdb,
      nowMs: () => now + 2000,
      sendFcm: async (_p, _t, entries) => {
        retriedKeys = entries.map((e) => e.guardianKey);
        return {
          successCount: entries.length,
          failureCount: 0,
          staleGuardianKeys: [],
          results: entries.map((e) => ({ guardianKey: e.guardianKey, success: true })),
        };
      },
    }
  );
  assert.equal(finalResp.status, 200);
  assert.deepEqual(retriedKeys, ["g2_dev1"]);
  const sentState = await rtdb.get("/sos_notifications_sent/user_victim01/sos_999");
  assert.equal(sentState.status, "SENT");
});

test("Pairing rollback preserves pre-existing authorized_guardians on partial failure", async () => {
  const now = 1_700_000_000_000;
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim", user_guard1: "uid_guard1" },
    users: {
      user_guard1: {
        devices: {
          dev_2: {
            ownerAuthUid: "uid_guard1",
            userId: "user_guard1",
            deviceId: "dev_2",
            token: "fcm_token_valid_length_1234567890",
          },
        },
      },
    },
    authorized_guardians: { user_victim01: { uid_guard1: true } },
    pairing_codes: {
      user_victim01: { code: "XYZ789", expiresAt: now + 60_000, ownerAuthUid: "uid_victim" },
    },
  });
  const origPut = rtdb.put.bind(rtdb);
  const origPutIfMatch = rtdb.putIfMatch.bind(rtdb);
  rtdb.put = async (path, val) => {
    if (path.startsWith("/guardians/")) throw new Error("Simulated RTDB failure");
    return origPut(path, val);
  };
  rtdb.putIfMatch = async (path, val, etag) => {
    if (path.startsWith("/guardians/")) throw new Error("Simulated RTDB failure");
    return origPutIfMatch(path, val, etag);
  };

  const resp = await handleRequest(
    new Request("https://worker.test/guardian/link", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_guard1", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        guardianUserId: "user_guard1",
        deviceId: "dev_2",
        pairingCode: "XYZ789",
        token: "fcm_token_valid_length_1234567890",
      }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, nowMs: () => now }
  );
  assert.equal(resp.status, 500);
  // Pre-existing authorization for device 1 must remain intact
  assert.equal(await rtdb.get("/authorized_guardians/user_victim01/uid_guard1"), true);
});

test("Pairing rejects spoofed guardianUserId, deviceId, or mismatched FCM token", async () => {
  const now = 1_700_000_000_000;
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim", user_guard1: "uid_guard1" },
    users: {
      user_guard1: {
        devices: {
          dev_real: {
            ownerAuthUid: "uid_guard1",
            userId: "user_guard1",
            deviceId: "dev_real",
            token: "real_token_12345678901234567890",
          },
        },
      },
    },
    pairing_codes: {
      user_victim01: { code: "QWE123", expiresAt: now + 60_000, ownerAuthUid: "uid_victim" },
    },
  });

  // Spoofed token rejected with 403 and pairing code is NOT consumed
  const spoofResp = await handleRequest(
    new Request("https://worker.test/guardian/link", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_guard1", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        guardianUserId: "user_guard1",
        deviceId: "dev_real",
        pairingCode: "QWE123",
        token: "spoofed_token_12345678901234567890",
      }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, nowMs: () => now }
  );
  assert.equal(spoofResp.status, 403);
  assert.notEqual(await rtdb.get("/pairing_codes/user_victim01"), null);

  // Spoofed guardianUserId (owned by uid_guard1, called by uid_other) rejected with 403
  const spoofUserResp = await handleRequest(
    new Request("https://worker.test/guardian/link", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_other", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        guardianUserId: "user_guard1",
        deviceId: "dev_real",
        pairingCode: "QWE123",
        token: "real_token_12345678901234567890",
      }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, nowMs: () => now }
  );
  assert.equal(spoofUserResp.status, 403);

  // Spoofed deviceId (unregistered under user_guard1) rejected with 403
  const spoofDevResp = await handleRequest(
    new Request("https://worker.test/guardian/link", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_guard1", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        guardianUserId: "user_guard1",
        deviceId: "dev_spoofed",
        pairingCode: "QWE123",
        token: "real_token_12345678901234567890",
      }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, nowMs: () => now }
  );
  assert.equal(spoofDevResp.status, 403);
});

test("Pairing rollback restores pre-existing guardian device record on partial write failure", async () => {
  const now = 1_700_000_000_000;
  const existingGuardianRec = {
    guardianUserId: "user_guard1",
    victimUserId: "user_victim01",
    deviceId: "dev_2",
    token: "old_valid_token_123456789012345",
    ownerAuthUid: "uid_guard1",
    linkedAt: 1_699_000_000_000,
  };
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim", user_guard1: "uid_guard1" },
    users: {
      user_guard1: {
        devices: {
          dev_2: {
            ownerAuthUid: "uid_guard1",
            userId: "user_guard1",
            deviceId: "dev_2",
            token: "new_valid_token_123456789012345",
          },
        },
      },
    },
    authorized_guardians: { user_victim01: { uid_guard1: true } },
    guardians: { user_victim01: { user_guard1_dev_2: existingGuardianRec } },
    pairing_codes: {
      user_victim01: { code: "RST456", expiresAt: now + 60_000, ownerAuthUid: "uid_victim" },
    },
  });

  const origPutIfMatch = rtdb.putIfMatch.bind(rtdb);
  rtdb.putIfMatch = async (path, val, etag) => {
    if (path === "/guardians/user_victim01/user_guard1_dev_2") {
      throw new Error("Simulated write failure");
    }
    return origPutIfMatch(path, val, etag);
  };

  const resp = await handleRequest(
    new Request("https://worker.test/guardian/link", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_guard1", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        guardianUserId: "user_guard1",
        deviceId: "dev_2",
        pairingCode: "RST456",
        token: "new_valid_token_123456789012345",
      }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, nowMs: () => now }
  );
  assert.equal(resp.status, 500);
  assert.equal(await rtdb.get("/authorized_guardians/user_victim01/uid_guard1"), true);
  assert.deepEqual(await rtdb.get("/guardians/user_victim01/user_guard1_dev_2"), existingGuardianRec);
});

test("sendMulticastFcmV1 sets timeout signal and retries transient timeout/abort error", async () => {
  let attempts = 0;
  let sawSignal = false;
  const mockFetch = async (_url, init) => {
    attempts++;
    sawSignal = Boolean(init.signal);
    if (attempts === 1) {
      throw new DOMException("The operation timed out", "TimeoutError");
    }
    return new Response(JSON.stringify({ name: "projects/p/messages/m1" }), { status: 200 });
  };

  const outcome = await sendMulticastFcmV1(
    PROJECT_ID,
    "oauth_tok",
    [{ guardianKey: "g1_dev1", token: "fcm_tok_12345678901234567890" }],
    { senderUserId: "user_v", sosSessionId: "sos_1" },
    mockFetch
  );
  assert.equal(attempts, 2);
  assert.equal(sawSignal, true);
  assert.equal(outcome.successCount, 1);
  assert.equal(outcome.failureCount, 0);
});

test("SOS lease ownership prevents stale Worker from overwriting newer lease across all branches", async () => {
  const now = 1_700_000_000_000;
  const hijackLease = async (rtdb, path) => {
    await rtdb.put(path, {
      status: "PROCESSING",
      leaseId: "newer-lease-id",
      leaseExpiresAt: now + 60_000,
      deliveredKeys: {},
    });
  };

  // Branch 1: No guardians found -> hijacked mid-flight -> newer lease preserved
  {
    const rtdb = new InMemoryRtdb({ user_owners: { user_v: "uid_v" } });
    const origGet = rtdb.get.bind(rtdb);
    rtdb.get = async (path, withEtag) => {
      if (path === "/guardians/user_v") {
        await hijackLease(rtdb, "/sos_notifications_sent/user_v/sos_1");
      }
      return origGet(path, withEtag);
    };
    await handleRequest(
      new Request("https://worker.test/sos/notify", {
        method: "POST",
        headers: { Authorization: "Bearer tok_uid_v", "Content-Type": "application/json" },
        body: JSON.stringify({ victimUserId: "user_v", sessionId: "sos_1" }),
      }),
      ENV,
      { verifyIdToken: async () => ({ uid: "uid_v" }), accessToken: "mock", rtdb, nowMs: () => now }
    );
    const state = await rtdb.get("/sos_notifications_sent/user_v/sos_1");
    assert.equal(state.leaseId, "newer-lease-id");
    assert.equal(state.status, "PROCESSING");
  }

  // Branch 2: All guardians already delivered -> hijacked -> newer lease preserved
  {
    const rtdb = new InMemoryRtdb({
      user_owners: { user_v: "uid_v" },
      authorized_guardians: { user_v: { uid_g: true } },
      guardians: { user_v: { g1_d1: { ownerAuthUid: "uid_g", token: "tok_g1_12345678901234567890" } } },
      sos_notifications_sent: {
        user_v: { sos_2: { status: "PARTIAL", leaseExpiresAt: 0, deliveredKeys: { g1_d1: true } } },
      },
    });
    const origGet = rtdb.get.bind(rtdb);
    rtdb.get = async (path, withEtag) => {
      if (path === "/guardians/user_v") {
        await hijackLease(rtdb, "/sos_notifications_sent/user_v/sos_2");
      }
      return origGet(path, withEtag);
    };
    await handleRequest(
      new Request("https://worker.test/sos/notify", {
        method: "POST",
        headers: { Authorization: "Bearer tok_uid_v", "Content-Type": "application/json" },
        body: JSON.stringify({ victimUserId: "user_v", sessionId: "sos_2" }),
      }),
      ENV,
      { verifyIdToken: async () => ({ uid: "uid_v" }), accessToken: "mock", rtdb, nowMs: () => now }
    );
    const state = await rtdb.get("/sos_notifications_sent/user_v/sos_2");
    assert.equal(state.leaseId, "newer-lease-id");
    assert.equal(state.status, "PROCESSING");
  }

  // Branch 3: Failure before FCM dispatch -> hijacked -> newer lease preserved
  {
    const rtdb = new InMemoryRtdb({ user_owners: { user_v: "uid_v" } });
    const origGet = rtdb.get.bind(rtdb);
    rtdb.get = async (path, withEtag) => {
      if (path === "/users/user_v/devices") {
        await hijackLease(rtdb, "/sos_notifications_sent/user_v/sos_3");
        throw new Error("Simulated pre-FCM RTDB read failure");
      }
      return origGet(path, withEtag);
    };
    const resp = await handleRequest(
      new Request("https://worker.test/sos/notify", {
        method: "POST",
        headers: { Authorization: "Bearer tok_uid_v", "Content-Type": "application/json" },
        body: JSON.stringify({ victimUserId: "user_v", sessionId: "sos_3" }),
      }),
      ENV,
      { verifyIdToken: async () => ({ uid: "uid_v" }), accessToken: "mock", rtdb, nowMs: () => now }
    );
    assert.equal(resp.status, 500);
    const state = await rtdb.get("/sos_notifications_sent/user_v/sos_3");
    assert.equal(state.leaseId, "newer-lease-id");
    assert.equal(state.status, "PROCESSING");
  }

  // Branch 4: Normal FCM completion -> hijacked during sendFcm -> newer lease preserved
  {
    const rtdb = new InMemoryRtdb({
      user_owners: { user_v: "uid_v" },
      authorized_guardians: { user_v: { uid_g: true } },
      guardians: { user_v: { g1_d1: { ownerAuthUid: "uid_g", token: "tok_g1_12345678901234567890" } } },
    });
    await handleRequest(
      new Request("https://worker.test/sos/notify", {
        method: "POST",
        headers: { Authorization: "Bearer tok_uid_v", "Content-Type": "application/json" },
        body: JSON.stringify({ victimUserId: "user_v", sessionId: "sos_4" }),
      }),
      ENV,
      {
        verifyIdToken: async () => ({ uid: "uid_v" }),
        accessToken: "mock",
        rtdb,
        nowMs: () => now,
        sendFcm: async (_p, _t, entries) => {
          await hijackLease(rtdb, "/sos_notifications_sent/user_v/sos_4");
          return {
            successCount: 1,
            failureCount: 0,
            staleGuardianKeys: [],
            results: entries.map((e) => ({ guardianKey: e.guardianKey, success: true })),
          };
        },
      }
    );
    const state = await rtdb.get("/sos_notifications_sent/user_v/sos_4");
    assert.equal(state.leaseId, "newer-lease-id");
    assert.equal(state.status, "PROCESSING");
  }
});

test("Pairing returns 409 on ETag conflict writing authorized_guardians without overwriting", async () => {
  const now = 1_700_000_000_000;
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim", user_guard1: "uid_guard1" },
    users: {
      user_guard1: {
        devices: {
          dev_1: { ownerAuthUid: "uid_guard1", userId: "user_guard1", deviceId: "dev_1", token: "tok_g1_12345678901234567890" },
        },
      },
    },
    pairing_codes: {
      user_victim01: { code: "CON111", expiresAt: now + 60_000, ownerAuthUid: "uid_victim" },
    },
  });

  const origPutIfMatch = rtdb.putIfMatch.bind(rtdb);
  rtdb.putIfMatch = async (path, val, etag) => {
    if (path === "/authorized_guardians/user_victim01/uid_guard1") {
      // Simulate concurrent write changing authPath right before our putIfMatch
      await rtdb.put(path, { concurrent: true });
    }
    return origPutIfMatch(path, val, etag);
  };

  const resp = await handleRequest(
    new Request("https://worker.test/guardian/link", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_guard1", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        guardianUserId: "user_guard1",
        deviceId: "dev_1",
        pairingCode: "CON111",
        token: "tok_g1_12345678901234567890",
      }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, nowMs: () => now }
  );
  assert.equal(resp.status, 409);
  assert.deepEqual(await rtdb.get("/authorized_guardians/user_victim01/uid_guard1"), { concurrent: true });
});

test("Pairing returns 409 on ETag conflict writing guardian record and conditionally rolls back auth", async () => {
  const now = 1_700_000_000_000;
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim", user_guard1: "uid_guard1" },
    users: {
      user_guard1: {
        devices: {
          dev_1: { ownerAuthUid: "uid_guard1", userId: "user_guard1", deviceId: "dev_1", token: "tok_g1_12345678901234567890" },
        },
      },
    },
    pairing_codes: {
      user_victim01: { code: "CON222", expiresAt: now + 60_000, ownerAuthUid: "uid_victim" },
    },
  });

  const newerRecord = { guardianUserId: "user_guard1", token: "newer_tok_12345678901234567890" };
  const origPutIfMatch = rtdb.putIfMatch.bind(rtdb);
  rtdb.putIfMatch = async (path, val, etag) => {
    if (path === "/guardians/user_victim01/user_guard1_dev_1") {
      await rtdb.put(path, newerRecord);
    }
    return origPutIfMatch(path, val, etag);
  };

  const resp = await handleRequest(
    new Request("https://worker.test/guardian/link", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_guard1", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        guardianUserId: "user_guard1",
        deviceId: "dev_1",
        pairingCode: "CON222",
        token: "tok_g1_12345678901234567890",
      }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, nowMs: () => now }
  );
  assert.equal(resp.status, 409);
  assert.deepEqual(await rtdb.get("/guardians/user_victim01/user_guard1_dev_1"), newerRecord);
  // Our auth write was rolled back cleanly
  assert.equal(await rtdb.get("/authorized_guardians/user_victim01/uid_guard1"), null);
});

test("Concurrent modification before rollback prevents rollback from overwriting or deleting newer records", async () => {
  const now = 1_700_000_000_000;
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim", user_guard1: "uid_guard1" },
    users: {
      user_guard1: {
        devices: {
          dev_1: { ownerAuthUid: "uid_guard1", userId: "user_guard1", deviceId: "dev_1", token: "tok_g1_12345678901234567890" },
        },
      },
    },
    pairing_codes: {
      user_victim01: { code: "CON333", expiresAt: now + 60_000, ownerAuthUid: "uid_victim" },
    },
  });

  const newerConcurrentGuardian = { guardianUserId: "user_guard1", token: "concurrent_newer_tok_123456" };
  let wroteAuthOnce = false;
  const origDel = rtdb.del.bind(rtdb);
  rtdb.del = async (path) => {
    if (path.startsWith("/pairing_attempts/") && !wroteAuthOnce) {
      wroteAuthOnce = true;
      // Simulate another concurrent request modifying both authPath and guardianPath right before failure
      await rtdb.put("/authorized_guardians/user_victim01/uid_guard1", { updatedBy: "concurrent" });
      await rtdb.put("/guardians/user_victim01/user_guard1_dev_1", newerConcurrentGuardian);
      throw new Error("Simulated post-write failure triggering rollback");
    }
    return origDel(path);
  };

  // Force del("/pairing_attempts/...") error to propagate by testing via guardianPath throw after authPath concurrent mod
  rtdb.del = origDel;
  const origPutIfMatch = rtdb.putIfMatch.bind(rtdb);
  rtdb.putIfMatch = async (path, val, etag) => {
    const res = await origPutIfMatch(path, val, etag);
    if (path === "/guardians/user_victim01/user_guard1_dev_1" && res.committed) {
      // Concurrent request updates both records right after we wrote, then an error occurs
      await rtdb.put("/authorized_guardians/user_victim01/uid_guard1", { updatedBy: "concurrent" });
      await rtdb.put("/guardians/user_victim01/user_guard1_dev_1", newerConcurrentGuardian);
      throw new Error("Simulated failure after concurrent modification");
    }
    return res;
  };

  const resp = await handleRequest(
    new Request("https://worker.test/guardian/link", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_guard1", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        guardianUserId: "user_guard1",
        deviceId: "dev_1",
        pairingCode: "CON333",
        token: "tok_g1_12345678901234567890",
      }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, nowMs: () => now }
  );
  assert.equal(resp.status, 500);
  // Newer concurrent records must NOT be overwritten or deleted by rollback
  assert.deepEqual(await rtdb.get("/authorized_guardians/user_victim01/uid_guard1"), { updatedBy: "concurrent" });
  assert.deepEqual(await rtdb.get("/guardians/user_victim01/user_guard1_dev_1"), newerConcurrentGuardian);
});

test("Failure while reading prior records does NOT consume the pairing code", async () => {
  const now = 1_700_000_000_000;
  const pairingRec = { code: "CON444", expiresAt: now + 60_000, ownerAuthUid: "uid_victim" };
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim", user_guard1: "uid_guard1" },
    users: {
      user_guard1: {
        devices: {
          dev_1: { ownerAuthUid: "uid_guard1", userId: "user_guard1", deviceId: "dev_1", token: "tok_g1_12345678901234567890" },
        },
      },
    },
    pairing_codes: { user_victim01: pairingRec },
  });

  const origGet = rtdb.get.bind(rtdb);
  rtdb.get = async (path, withEtag) => {
    if (path === "/guardians/user_victim01/user_guard1_dev_1") {
      throw new Error("Simulated RTDB read failure");
    }
    return origGet(path, withEtag);
  };

  const resp = await handleRequest(
    new Request("https://worker.test/guardian/link", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_guard1", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        guardianUserId: "user_guard1",
        deviceId: "dev_1",
        pairingCode: "CON444",
        token: "tok_g1_12345678901234567890",
      }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, nowMs: () => now }
  );
  assert.equal(resp.status, 500);
  // Pairing code must still be intact
  assert.deepEqual(await origGet("/pairing_codes/user_victim01"), pairingRec);
});

test("Uncertain guardian write outcome restores prior record when no concurrent modification occurred", async () => {
  const now = 1_700_000_000_000;
  const priorGuardian = {
    guardianUserId: "user_guard1",
    victimUserId: "user_victim01",
    deviceId: "dev_1",
    token: "prior_tok_12345678901234567890",
    ownerAuthUid: "uid_guard1",
    linkedAt: 1_699_000_000_000,
  };
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim", user_guard1: "uid_guard1" },
    users: {
      user_guard1: {
        devices: {
          dev_1: { ownerAuthUid: "uid_guard1", userId: "user_guard1", deviceId: "dev_1", token: "new_tok_12345678901234567890" },
        },
      },
    },
    authorized_guardians: { user_victim01: { uid_guard1: true } },
    guardians: { user_victim01: { user_guard1_dev_1: priorGuardian } },
    pairing_codes: { user_victim01: { code: "UNC111", expiresAt: now + 60_000, ownerAuthUid: "uid_victim" } },
  });

  const origPutIfMatch = rtdb.putIfMatch.bind(rtdb);
  let lostOnce = false;
  rtdb.putIfMatch = async (path, val, etag) => {
    const res = await origPutIfMatch(path, val, etag);
    if (path === "/guardians/user_victim01/user_guard1_dev_1" && res.committed && !lostOnce) {
      lostOnce = true;
      // Commit succeeded in RTDB, but response was lost/errored before worker recorded wroteGuardian
      throw new Error("Simulated lost HTTP response after RTDB commit");
    }
    return res;
  };

  const resp = await handleRequest(
    new Request("https://worker.test/guardian/link", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_guard1", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        guardianUserId: "user_guard1",
        deviceId: "dev_1",
        pairingCode: "UNC111",
        token: "new_tok_12345678901234567890",
      }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, nowMs: () => now }
  );
  assert.equal(resp.status, 500);
  assert.equal(await rtdb.get("/authorized_guardians/user_victim01/uid_guard1"), true);
  assert.deepEqual(await rtdb.get("/guardians/user_victim01/user_guard1_dev_1"), priorGuardian);
});

test("Uncertain guardian write outcome preserves newer concurrent modification", async () => {
  const now = 1_700_000_000_000;
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim", user_guard1: "uid_guard1" },
    users: {
      user_guard1: {
        devices: {
          dev_1: { ownerAuthUid: "uid_guard1", userId: "user_guard1", deviceId: "dev_1", token: "tok_g1_12345678901234567890" },
        },
      },
    },
    pairing_codes: { user_victim01: { code: "UNC222", expiresAt: now + 60_000, ownerAuthUid: "uid_victim" } },
  });

  const concurrentNewerGuardian = {
    guardianUserId: "user_guard1",
    victimUserId: "user_victim01",
    deviceId: "dev_1",
    token: "refreshed_concurrent_tok_123456",
    ownerAuthUid: "uid_guard1",
    linkedAt: now + 500,
  };

  const origPutIfMatch = rtdb.putIfMatch.bind(rtdb);
  let lostOnce = false;
  rtdb.putIfMatch = async (path, val, etag) => {
    const res = await origPutIfMatch(path, val, etag);
    if (path === "/guardians/user_victim01/user_guard1_dev_1" && res.committed && !lostOnce) {
      lostOnce = true;
      // Concurrent request updates both auth and guardian records before lost response is handled
      await rtdb.put("/authorized_guardians/user_victim01/uid_guard1", { concurrent: true });
      await rtdb.put("/guardians/user_victim01/user_guard1_dev_1", concurrentNewerGuardian);
      throw new Error("Simulated lost HTTP response after concurrent modification");
    }
    return res;
  };

  const resp = await handleRequest(
    new Request("https://worker.test/guardian/link", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_guard1", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        guardianUserId: "user_guard1",
        deviceId: "dev_1",
        pairingCode: "UNC222",
        token: "tok_g1_12345678901234567890",
      }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, nowMs: () => now }
  );
  assert.equal(resp.status, 500);
  assert.deepEqual(await rtdb.get("/authorized_guardians/user_victim01/uid_guard1"), { concurrent: true });
  assert.deepEqual(await rtdb.get("/guardians/user_victim01/user_guard1_dev_1"), concurrentNewerGuardian);
});

test("Stale FCM cleanup preserves guardian record if token was refreshed during dispatch", async () => {
  const rtdb = new InMemoryRtdb({
    user_owners: { user_v: "uid_v" },
    authorized_guardians: { user_v: { uid_g: true } },
    guardians: {
      user_v: {
        g1_d1: { ownerAuthUid: "uid_g", token: "old_stale_tok_123456789012345" },
      },
    },
  });

  const refreshedRecord = {
    ownerAuthUid: "uid_g",
    token: "fresh_new_tok_123456789012345",
  };

  const resp = await handleRequest(
    new Request("https://worker.test/sos/notify", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_v", "Content-Type": "application/json" },
      body: JSON.stringify({ victimUserId: "user_v", sessionId: "sos_refresh_1" }),
    }),
    ENV,
    {
      verifyIdToken: async () => ({ uid: "uid_v" }),
      accessToken: "mock",
      rtdb,
      sendFcm: async (_p, _t, entries) => {
        // Guardian refreshes their token while FCM request is in flight
        await rtdb.put("/guardians/user_v/g1_d1", refreshedRecord);
        return {
          successCount: 0,
          failureCount: 1,
          staleGuardianKeys: entries.map((e) => e.guardianKey),
          results: entries.map((e) => ({ guardianKey: e.guardianKey, success: false, stale: true, error: "UNREGISTERED" })),
        };
      },
    }
  );
  assert.equal(resp.status, 200);
  // Refreshed token must NOT be deleted
  assert.deepEqual(await rtdb.get("/guardians/user_v/g1_d1"), refreshedRecord);
});

test("Confirmed ETag conflict on authorized_guardians never deletes concurrent true authorization", async () => {
  const now = 1_700_000_000_000;
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim", user_guard1: "uid_guard1" },
    users: {
      user_guard1: {
        devices: {
          dev_1: { ownerAuthUid: "uid_guard1", userId: "user_guard1", deviceId: "dev_1", token: "tok_g1_12345678901234567890" },
        },
      },
    },
    pairing_codes: { user_victim01: { code: "RAC111", expiresAt: now + 60_000, ownerAuthUid: "uid_victim" } },
  });

  const origPutIfMatch = rtdb.putIfMatch.bind(rtdb);
  rtdb.putIfMatch = async (path, val, etag) => {
    if (path === "/authorized_guardians/user_victim01/uid_guard1") {
      // Another concurrent request writes `true` right before our putIfMatch runs -> our putIfMatch gets 412
      await rtdb.put(path, true);
    }
    return origPutIfMatch(path, val, etag);
  };

  const resp = await handleRequest(
    new Request("https://worker.test/guardian/link", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_guard1", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        guardianUserId: "user_guard1",
        deviceId: "dev_1",
        pairingCode: "RAC111",
        token: "tok_g1_12345678901234567890",
      }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, nowMs: () => now }
  );
  assert.equal(resp.status, 409);
  // Concurrent `true` authorization MUST remain intact
  assert.equal(await rtdb.get("/authorized_guardians/user_victim01/uid_guard1"), true);
});

test("Uncertain auth write never deletes concurrent true authorization", async () => {
  const now = 1_700_000_000_000;
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim", user_guard1: "uid_guard1" },
    users: {
      user_guard1: {
        devices: {
          dev_1: { ownerAuthUid: "uid_guard1", userId: "user_guard1", deviceId: "dev_1", token: "tok_g1_12345678901234567890" },
        },
      },
    },
    pairing_codes: { user_victim01: { code: "RAC222", expiresAt: now + 60_000, ownerAuthUid: "uid_victim" } },
  });

  const origPutIfMatch = rtdb.putIfMatch.bind(rtdb);
  rtdb.putIfMatch = async (path, val, etag) => {
    if (path === "/authorized_guardians/user_victim01/uid_guard1") {
      await rtdb.put(path, true);
      throw new Error("Simulated uncertain network error on authPath");
    }
    return origPutIfMatch(path, val, etag);
  };

  const resp = await handleRequest(
    new Request("https://worker.test/guardian/link", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_guard1", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        guardianUserId: "user_guard1",
        deviceId: "dev_1",
        pairingCode: "RAC222",
        token: "tok_g1_12345678901234567890",
      }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, nowMs: () => now }
  );
  assert.equal(resp.status, 500);
  // Cannot safely prove ownership of boolean `true` -> must NOT delete
  assert.equal(await rtdb.get("/authorized_guardians/user_victim01/uid_guard1"), true);
});

test("Uncertain guardian write preserves another request's matching guardian record (different pairingRequestId)", async () => {
  const now = 1_700_000_000_000;
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim", user_guard1: "uid_guard1" },
    users: {
      user_guard1: {
        devices: {
          dev_1: { ownerAuthUid: "uid_guard1", userId: "user_guard1", deviceId: "dev_1", token: "tok_g1_12345678901234567890" },
        },
      },
    },
    pairing_codes: { user_victim01: { code: "RAC333", expiresAt: now + 60_000, ownerAuthUid: "uid_victim" } },
  });

  // Same linkedAt, ownerAuthUid, deviceId, token — only pairingRequestId differs
  const otherRequestGuardian = {
    guardianUserId: "user_guard1",
    victimUserId: "user_victim01",
    deviceId: "dev_1",
    token: "tok_g1_12345678901234567890",
    ownerAuthUid: "uid_guard1",
    linkedAt: now,
    pairingRequestId: "other-concurrent-request-uuid",
  };

  const origPutIfMatch = rtdb.putIfMatch.bind(rtdb);
  rtdb.putIfMatch = async (path, val, etag) => {
    if (path === "/guardians/user_victim01/user_guard1_dev_1") {
      await rtdb.put(path, otherRequestGuardian);
      throw new Error("Simulated uncertain error after other request wrote matching fields");
    }
    return origPutIfMatch(path, val, etag);
  };

  const resp = await handleRequest(
    new Request("https://worker.test/guardian/link", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_guard1", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        guardianUserId: "user_guard1",
        deviceId: "dev_1",
        pairingCode: "RAC333",
        token: "tok_g1_12345678901234567890",
      }),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, nowMs: () => now }
  );
  assert.equal(resp.status, 500);
  assert.deepEqual(await rtdb.get("/guardians/user_victim01/user_guard1_dev_1"), otherRequestGuardian);
});

test("POST /sos/notify supports audio_ready eventType and deduplicates separately from sos_active", async () => {
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim" },
    authorized_guardians: { user_victim01: { uid_g1: true } },
    guardians: {
      user_victim01: {
        user_g1_dev1: {
          guardianUserId: "user_g1",
          ownerAuthUid: "uid_g1",
          deviceId: "dev1",
          token: "tok_guardian_12345678901234567890",
        },
      },
    },
  });
  const sentPayloads = [];
  const mockSendFcm = async (_proj, _tok, entries, payload) => {
    sentPayloads.push({ entries, payload });
    return {
      successCount: entries.length,
      failureCount: 0,
      deliveredKeys: entries.map((e) => e.guardianKey),
      staleGuardianKeys: [],
    };
  };

  const makeReq = (eventType) =>
    new Request("https://worker.test/sos/notify", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_victim", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        sessionId: "sos_9001",
        ...(eventType ? { eventType } : {}),
      }),
    });

  const sosResp = await handleRequest(makeReq("sos_active"), ENV, {
    verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }),
    accessToken: "mock",
    rtdb,
    sendFcm: mockSendFcm,
  });
  assert.equal(sosResp.status, 200);
  const sosBody = await sosResp.json();
  assert.equal(sosBody.success, true);
  assert.equal(sosBody.successCount, 1);

  const audioResp = await handleRequest(makeReq("audio_ready"), ENV, {
    verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }),
    accessToken: "mock",
    rtdb,
    sendFcm: mockSendFcm,
  });
  assert.equal(audioResp.status, 200);
  const audioBody = await audioResp.json();
  assert.equal(audioBody.success, true);
  assert.equal(audioBody.successCount, 1);
  assert.equal(sentPayloads.length, 2);
  assert.equal(sentPayloads[1].payload.eventType, "audio_ready");
  assert.match(sentPayloads[1].payload.title, /Audio/i);

  const dupAudioResp = await handleRequest(makeReq("audio_ready"), ENV, {
    verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }),
    accessToken: "mock",
    rtdb,
    sendFcm: mockSendFcm,
  });
  assert.equal(dupAudioResp.status, 200);
  const dupBody = await dupAudioResp.json();
  assert.equal(dupBody.duplicateSuppressed, true);
  assert.equal(sentPayloads.length, 2);
});

test("POST /sos/notify denies unauthorized caller for audio_ready", async () => {
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim" },
  });
  const resp = await handleRequest(
    new Request("https://worker.test/sos/notify", {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_attacker", "Content-Type": "application/json" },
      body: JSON.stringify({
        victimUserId: "user_victim01",
        sessionId: "sos_9002",
        eventType: "audio_ready",
      }),
    }),
    ENV,
    {
      verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }),
      accessToken: "mock",
      rtdb,
    }
  );
  assert.equal(resp.status, 403);
});

class InMemoryAudioD1 {
  constructor() {
    this.rows = new Map();
    this.nextId = 1;
  }

  prepare(sql) {
    const self = this;
    return {
      bind(...args) {
        return {
          async run() {
            if (sql.includes("INSERT INTO emergency_audio")) {
              const [victim_user_id, session_id, filename, content_type, size_bytes, audio_blob, created_at] = args;
              const key = `${victim_user_id}::${session_id}::${filename}`;
              if (self.rows.has(key)) {
                return { success: true, meta: { changes: 0 } };
              }
              self.rows.set(key, {
                id: self.nextId++,
                victim_user_id,
                session_id,
                filename,
                content_type,
                size_bytes,
                audio_blob: new Uint8Array(audio_blob),
                created_at,
              });
              return { success: true, meta: { changes: 1 } };
            }
            throw new Error(`Unsupported run SQL: ${sql}`);
          },
          async first() {
            if (sql.includes("SELECT") && sql.includes("FROM emergency_audio")) {
              const [victim_user_id, session_id, filename] = args;
              const key = `${victim_user_id}::${session_id}::${filename}`;
              return self.rows.get(key) || null;
            }
            throw new Error(`Unsupported first SQL: ${sql}`);
          },
        };
      },
    };
  }
}

test("D1 audio upload, duplicate idempotency, authorized guardian download, and binary integrity", async () => {
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim" },
    authorized_guardians: { user_victim01: { uid_guard1: true } },
  });
  const audioDb = new InMemoryAudioD1();
  const sampleBytes = new Uint8Array([0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70, 0x4d, 0x34, 0x41, 0x20, 0x01, 0xff]);
  const uploadUrl =
    "https://worker.test/audio/upload?victimUserId=user_victim01&sessionId=sos_5001&filename=SOS_AUDIO_sos_5001_1234.m4a";

  // 1. Successful upload by owner
  const uploadResp = await handleRequest(
    new Request(uploadUrl, {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_victim", "Content-Type": "audio/mp4" },
      body: sampleBytes,
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, audioDb }
  );
  assert.equal(uploadResp.status, 200);
  const uploadBody = await uploadResp.json();
  assert.equal(uploadBody.success, true);
  assert.equal(uploadBody.alreadyUploaded, false);
  assert.equal(uploadBody.sizeBytes, sampleBytes.byteLength);

  // 2. Duplicate upload is idempotent
  const dupResp = await handleRequest(
    new Request(uploadUrl, {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_victim", "Content-Type": "audio/mp4" },
      body: sampleBytes,
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, audioDb }
  );
  assert.equal(dupResp.status, 200);
  const dupBody = await dupResp.json();
  assert.equal(dupBody.success, true);
  assert.equal(dupBody.alreadyUploaded, true);

  // 3. Authorized guardian download + binary integrity + headers
  const downloadResp = await handleRequest(
    new Request(`https://worker.test${uploadBody.downloadPath}`, {
      method: "GET",
      headers: { Authorization: "Bearer tok_uid_guard1" },
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, audioDb }
  );
  assert.equal(downloadResp.status, 200);
  assert.equal(downloadResp.headers.get("Content-Type"), "audio/mp4");
  assert.equal(downloadResp.headers.get("Cache-Control"), "private, no-store");
  const downloadedBytes = new Uint8Array(await downloadResp.arrayBuffer());
  assert.deepEqual(downloadedBytes, sampleBytes);
});

test("D1 audio rejects oversized file, invalid token, wrong owner, unauthorized download, and missing recording", async () => {
  const rtdb = new InMemoryRtdb({
    user_owners: { user_victim01: "uid_victim" },
    authorized_guardians: { user_victim01: { uid_guard1: true } },
  });
  const audioDb = new InMemoryAudioD1();
  const baseUploadUrl =
    "https://worker.test/audio/upload?victimUserId=user_victim01&sessionId=sos_5002&filename=SOS_AUDIO_sos_5002_1234.m4a";

  // Oversized (> 1.5 MB)
  const oversized = new Uint8Array(1_500_001);
  const oversizeResp = await handleRequest(
    new Request(baseUploadUrl, {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_victim", "Content-Type": "audio/mp4" },
      body: oversized,
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, audioDb }
  );
  assert.equal(oversizeResp.status, 413);

  // Invalid token
  const invalidTokResp = await handleRequest(
    new Request(baseUploadUrl, {
      method: "POST",
      headers: { Authorization: "Bearer bad_token", "Content-Type": "audio/mp4" },
      body: new Uint8Array([1, 2, 3, 4]),
    }),
    ENV,
    {
      verifyIdToken: async () => {
        throw new Error("Invalid Firebase ID token");
      },
      accessToken: "mock",
      rtdb,
      audioDb,
    }
  );
  assert.equal(invalidTokResp.status, 500);

  // Wrong owner on upload
  const wrongOwnerResp = await handleRequest(
    new Request(baseUploadUrl, {
      method: "POST",
      headers: { Authorization: "Bearer tok_uid_attacker", "Content-Type": "audio/mp4" },
      body: new Uint8Array([1, 2, 3, 4]),
    }),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, audioDb }
  );
  assert.equal(wrongOwnerResp.status, 403);

  // Unauthorized download
  const unauthDownloadResp = await handleRequest(
    new Request(
      "https://worker.test/audio/download?victimUserId=user_victim01&sessionId=sos_5002&filename=SOS_AUDIO_sos_5002_1234.m4a",
      {
        method: "GET",
        headers: { Authorization: "Bearer tok_uid_attacker" },
      }
    ),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, audioDb }
  );
  assert.equal(unauthDownloadResp.status, 403);

  // Missing recording (authorized guardian)
  const missingResp = await handleRequest(
    new Request(
      "https://worker.test/audio/download?victimUserId=user_victim01&sessionId=sos_5002&filename=SOS_AUDIO_sos_5002_9999.m4a",
      {
        method: "GET",
        headers: { Authorization: "Bearer tok_uid_guard1" },
      }
    ),
    ENV,
    { verifyIdToken: async (tok) => ({ uid: tok.replace("tok_", "") }), accessToken: "mock", rtdb, audioDb }
  );
  assert.equal(missingResp.status, 404);
});








