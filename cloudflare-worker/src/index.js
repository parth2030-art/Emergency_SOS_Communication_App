import { verifyFirebaseIdToken } from "./firebaseAuth.js";
import { getGoogleAccessToken } from "./googleAccessToken.js";
import { RtdbClient } from "./rtdbClient.js";
import { sendMulticastFcmV1 } from "./fcmClient.js";
import {
  ApiError,
  validateSafeId,
  validateSessionId,
  validatePairingCode,
  validateFcmToken,
  validateAudioFilename,
} from "./validators.js";

const MAX_PAIRING_ATTEMPTS = 5;
const PAIRING_ATTEMPT_WINDOW_MS = 10 * 60 * 1000;
const PAIRING_LOCKOUT_MS = 5 * 60 * 1000;
// Must exceed worst-case FCM HTTP v1 dispatch (2 attempts * 8s timeout = ~16s) with generous margin.
const SOS_LEASE_MS = 60 * 1000;
const MAX_BODY_BYTES = 16 * 1024;
const MAX_AUDIO_BYTES = 1_500_000; // 1.5 MB limit (safely below D1 2 MB row/BLOB cap)

function jsonResponse(status, body) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json",
      "Cache-Control": "no-store",
    },
  });
}

async function parseJsonBody(request) {
  const contentLength = Number(request.headers.get("Content-Length") || 0);
  if (contentLength > MAX_BODY_BYTES) {
    throw new ApiError(413, "payload-too-large", "Request payload exceeds 16 KB limit.");
  }

  let rawText;
  try {
    rawText = await request.text();
  } catch {
    throw new ApiError(400, "invalid-argument", "Unable to read request body.");
  }

  if (new TextEncoder().encode(rawText).length > MAX_BODY_BYTES) {
    throw new ApiError(413, "payload-too-large", "Request payload exceeds 16 KB limit.");
  }

  try {
    const body = JSON.parse(rawText);
    if (!body || typeof body !== "object" || Array.isArray(body)) {
      throw new ApiError(400, "invalid-argument", "JSON object request body required.");
    }
    return body;
  } catch (err) {
    if (err instanceof ApiError) throw err;
    throw new ApiError(400, "invalid-argument", "Invalid JSON request body.");
  }
}

function extractBearerToken(request) {
  const authHeader = request.headers.get("Authorization") || "";
  const match = authHeader.match(/^Bearer\s+(.+)$/i);
  if (!match || !match[1]) {
    throw new ApiError(401, "unauthenticated", "Missing Authorization Bearer Firebase ID token.");
  }
  return match[1].trim();
}

async function recordFailedPairingAttempt(rtdb, victimUserId, guardianAuthUid, nowMs) {
  const attemptPath = `/pairing_attempts/${victimUserId}/${guardianAuthUid}`;
  for (let i = 0; i < 3; i++) {
    const { value: current, etag } = await rtdb.get(attemptPath, true);
    let next;
    if (!current || nowMs - Number(current.windowStart || 0) > PAIRING_ATTEMPT_WINDOW_MS) {
      next = { count: 1, windowStart: nowMs, lockedUntil: 0 };
    } else {
      const nextCount = Number(current.count || 0) + 1;
      next = {
        count: nextCount,
        windowStart: Number(current.windowStart || nowMs),
        lockedUntil: nextCount >= MAX_PAIRING_ATTEMPTS ? nowMs + PAIRING_LOCKOUT_MS : 0,
      };
    }
    const res = await rtdb.putIfMatch(attemptPath, next, etag || "null_etag");
    if (res.committed) return next;
  }
  return null;
}

/**
 * Atomically updates `/sos_notifications_sent/{victimUserId}/{sessionId}` only if
 * the caller still owns the active `leaseId` and matching RTDB ETag.
 */
async function finalizeSosLeaseState(rtdb, sentPath, leaseId, patchFields) {
  const { value: latestSent, etag: latestEtag } = await rtdb.get(sentPath, true);
  if (!latestSent || latestSent.leaseId !== leaseId || !latestEtag) {
    return false;
  }
  const res = await rtdb.putIfMatch(
    sentPath,
    {
      ...latestSent,
      ...patchFields,
    },
    latestEtag
  );
  return res.committed;
}

/**
 * POST /sos/notify
 * Verifies victim ownership, acquires an atomic ETag lease with per-device delivery tracking
 * so expired leases, total failures, and partial failures recover safely without re-notifying
 * devices that already received the alert.
 */
async function handleSosNotify(callerUid, body, env, deps) {
  const victimUserId = validateSafeId(body.victimUserId, "Victim User ID");
  const sessionId = validateSessionId(body.sessionId);
  const eventType = body.eventType === "audio_ready" ? "audio_ready" : "sos_active";
  const lockKey = eventType === "audio_ready" ? `${sessionId}_audio` : sessionId;
  const nowMs = deps.nowMs();
  const rtdb = deps.rtdb;

  // 1. Verify caller owns the victimUserId
  const ownerUid = await rtdb.get(`/user_owners/${victimUserId}`);
  if (!ownerUid || String(ownerUid).trim() !== callerUid) {
    throw new ApiError(403, "permission-denied", "Caller is not the authenticated owner of this Victim User ID.");
  }

  // 2. Atomic lease + state check on /sos_notifications_sent/{victimUserId}/{lockKey}
  const sentPath = `/sos_notifications_sent/${victimUserId}/${lockKey}`;
  const { value: currentSent, etag: sentEtag } = await rtdb.get(sentPath, true);

  if (currentSent && typeof currentSent === "object") {
    if (currentSent.status === "SENT") {
      return jsonResponse(200, {
        success: true,
        duplicateSuppressed: true,
        message: "SOS notification already dispatched for this session.",
      });
    }
    if (
      currentSent.status === "PROCESSING" &&
      nowMs < Number(currentSent.leaseExpiresAt || 0)
    ) {
      return jsonResponse(200, {
        success: true,
        duplicateSuppressed: true,
        inFlight: true,
        message: "SOS notification dispatch already in progress.",
      });
    }
  }

  const priorDeliveredKeys =
    currentSent && typeof currentSent.deliveredKeys === "object" && currentSent.deliveredKeys
      ? { ...currentSent.deliveredKeys }
      : {};

  const leaseId = crypto.randomUUID();
  const processingState = {
    sentAt: currentSent?.sentAt || nowMs,
    status: "PROCESSING",
    leaseId,
    leaseExpiresAt: nowMs + SOS_LEASE_MS,
    requestedBy: callerUid,
    deliveredKeys: priorDeliveredKeys,
  };

  const lockRes = await rtdb.putIfMatch(sentPath, processingState, sentEtag || "null_etag");
  if (!lockRes.committed) {
    return jsonResponse(200, {
      success: true,
      duplicateSuppressed: true,
      message: "Concurrent SOS notification request suppressed.",
    });
  }

  let fcmAttempted = false;
  try {
    // 3. Collect victim's own device tokens so we never notify the victim device
    const victimDevices = (await rtdb.get(`/users/${victimUserId}/devices`)) || {};
    const victimTokens = new Set();
    for (const dev of Object.values(victimDevices)) {
      if (dev && typeof dev.token === "string" && dev.token.trim()) {
        victimTokens.add(dev.token.trim());
      }
    }

    // 4. Collect explicitly linked & authorized guardian tokens not yet delivered
    const authorizedMap = (await rtdb.get(`/authorized_guardians/${victimUserId}`)) || {};
    const guardiansMap = (await rtdb.get(`/guardians/${victimUserId}`)) || {};

    const tokenEntries = [];
    const seenTokens = new Set();

    for (const [guardianKey, guardianRec] of Object.entries(guardiansMap)) {
      if (!guardianRec || typeof guardianRec !== "object") continue;
      if (priorDeliveredKeys[guardianKey] === true) continue;
      const gUid = String(guardianRec.ownerAuthUid || "").trim();
      const token = String(guardianRec.token || "").trim();
      if (!gUid || authorizedMap[gUid] !== true) continue;
      if (!token || victimTokens.has(token) || seenTokens.has(token)) continue;
      seenTokens.add(token);
      tokenEntries.push({ guardianKey, token });
    }

    if (tokenEntries.length === 0) {
      const alreadyDeliveredCount = Object.keys(priorDeliveredKeys).length;
      if (alreadyDeliveredCount > 0) {
        await finalizeSosLeaseState(rtdb, sentPath, leaseId, {
          status: "SENT",
          leaseExpiresAt: 0,
          finishedAt: deps.nowMs(),
        }).catch(() => {});
        return jsonResponse(200, {
          success: true,
          duplicateSuppressed: true,
          message: "All authorized guardian devices already notified.",
        });
      }
      await finalizeSosLeaseState(rtdb, sentPath, leaseId, {
        status: "NO_GUARDIANS",
        leaseExpiresAt: 0,
        finishedAt: deps.nowMs(),
      }).catch(() => {});
      return jsonResponse(200, {
        success: false,
        reason: "no_guardians",
        message: "No linked guardians with valid FCM tokens.",
      });
    }

    // 5. Send FCM HTTP v1 multicast
    fcmAttempted = true;
    const fcmOutcome = await deps.sendFcm(
      env.FIREBASE_PROJECT_ID,
      deps.accessToken,
      tokenEntries,
      {
        senderUserId: victimUserId,
        sosSessionId: sessionId,
        eventType,
        role: "guardian",
        title:
          eventType === "audio_ready"
            ? "🎙️ Emergency Audio Recording Ready"
            : "🚨 Emergency SOS Alert",
        body:
          eventType === "audio_ready"
            ? `${victimUserId} uploaded an emergency audio clip. Tap to listen.`
            : `Emergency SOS activated by ${victimUserId}. Tap to view live location & route.`,
        timestamp: String(body.timestamp || nowMs),
      }
    );

    const updatedDelivered = { ...priorDeliveredKeys };
    const failedKeys = {};
    const staleSet = new Set(fcmOutcome.staleGuardianKeys || []);

    for (const r of fcmOutcome.results || []) {
      if (r.success) {
        updatedDelivered[r.guardianKey] = true;
      } else if (!staleSet.has(r.guardianKey)) {
        failedKeys[r.guardianKey] = String(r.error || "fcm-error");
      }
    }

    const remainingFailures = Object.keys(failedKeys).length;
    const totalDelivered = Object.keys(updatedDelivered).length;
    const finalStatus =
      remainingFailures === 0 && (fcmOutcome.successCount > 0 || totalDelivered > 0)
        ? "SENT"
        : totalDelivered > 0
          ? "PARTIAL"
          : "FAILED";

    // 6. Safely clean up ONLY stale tokens that still match the exact failed token,
    // using conditional ETag delete so refreshed tokens are never removed.
    try {
      const tokenByKey = new Map(tokenEntries.map((e) => [e.guardianKey, e.token]));
      await Promise.all(
        (fcmOutcome.staleGuardianKeys || []).map(async (k) => {
          try {
            const staleToken = tokenByKey.get(k);
            if (!staleToken) return;
            const gPath = `/guardians/${victimUserId}/${k}`;
            const { value: curRec, etag: curEtag } = await rtdb.get(gPath, true);
            if (
              curRec &&
              typeof curRec === "object" &&
              String(curRec.token || "").trim() === staleToken &&
              curEtag
            ) {
              await rtdb.putIfMatch(gPath, null, curEtag);
            }
          } catch {
            // Best-effort stale cleanup; never block state finalization
          }
        })
      );
      await finalizeSosLeaseState(rtdb, sentPath, leaseId, {
        status: finalStatus,
        leaseExpiresAt: 0,
        deliveredKeys: updatedDelivered,
        failedKeys,
        successCount: fcmOutcome.successCount,
        failureCount: fcmOutcome.failureCount,
        finishedAt: deps.nowMs(),
      });
    } catch {
      // If FCM was accepted and status patch fails, the 60s lease remains as a bounded guard
    }

    if (fcmOutcome.successCount === 0 && remainingFailures > 0) {
      return jsonResponse(502, {
        success: false,
        code: "fcm-delivery-failed",
        message: "Failed to deliver FCM notification to any guardian device. Retry permitted.",
        successCount: 0,
        failureCount: fcmOutcome.failureCount,
      });
    }

    return jsonResponse(200, {
      success: true,
      partial: finalStatus === "PARTIAL",
      successCount: fcmOutcome.successCount,
      failureCount: fcmOutcome.failureCount,
      staleTokensRemoved: (fcmOutcome.staleGuardianKeys || []).length,
    });
  } catch (err) {
    if (!fcmAttempted) {
      await finalizeSosLeaseState(rtdb, sentPath, leaseId, {
        status: "FAILED",
        leaseExpiresAt: 0,
        finishedAt: deps.nowMs(),
      }).catch(() => {});
    }
    throw err;
  }
}

/**
 * POST /guardian/link
 * Atomically validates and consumes a 6-character victim pairing code,
 * rate-limits failed attempts, and authorizes the guardian device.
 */
async function handleGuardianLink(callerUid, body, deps) {
  const victimUserId = validateSafeId(body.victimUserId, "Victim User ID");
  const guardianUserId = validateSafeId(body.guardianUserId, "Guardian User ID");
  const deviceId = validateSafeId(body.deviceId, "Device ID");
  const pairingCode = validatePairingCode(body.pairingCode);
  const token = validateFcmToken(body.token);
  const nowMs = deps.nowMs();
  const rtdb = deps.rtdb;

  if (victimUserId.toLowerCase() === guardianUserId.toLowerCase()) {
    throw new ApiError(400, "invalid-argument", "Cannot link a device to its own User ID.");
  }

  // 0. Verify guardianUserId, deviceId, and FCM token belong to the authenticated caller's registered device
  const guardianOwnerUid = String((await rtdb.get(`/user_owners/${guardianUserId}`)) || "").trim();
  if (!guardianOwnerUid || guardianOwnerUid !== callerUid) {
    throw new ApiError(
      403,
      "permission-denied",
      "Guardian User ID does not belong to the authenticated device."
    );
  }

  const registeredDevice = await rtdb.get(`/users/${guardianUserId}/devices/${deviceId}`);
  if (
    !registeredDevice ||
    typeof registeredDevice !== "object" ||
    String(registeredDevice.ownerAuthUid || "").trim() !== callerUid ||
    String(registeredDevice.userId || "").trim() !== guardianUserId ||
    String(registeredDevice.deviceId || "").trim() !== deviceId ||
    String(registeredDevice.token || "").trim() !== token
  ) {
    throw new ApiError(
      403,
      "permission-denied",
      "Guardian device record and FCM token must be registered by this authenticated device first."
    );
  }

  // 1. Check failed-attempt lockout
  const attemptPath = `/pairing_attempts/${victimUserId}/${callerUid}`;
  const attemptRec = await rtdb.get(attemptPath);
  if (attemptRec && Number(attemptRec.lockedUntil || 0) > nowMs) {
    throw new ApiError(
      429,
      "resource-exhausted",
      "Too many failed pairing attempts. Please wait a few minutes before retrying."
    );
  }

  // 2. Read prior authorization and guardian device records (with ETags) BEFORE consuming pairing code
  const guardianKey = `${guardianUserId}_${deviceId}`;
  const authPath = `/authorized_guardians/${victimUserId}/${callerUid}`;
  const guardianPath = `/guardians/${victimUserId}/${guardianKey}`;
  const { value: priorAuth, etag: priorAuthEtag } = await rtdb.get(authPath, true);
  const { value: priorGuardianRecord, etag: priorGuardianEtag } = await rtdb.get(guardianPath, true);
  const hadPriorAuth = priorAuth === true;
  const hadPriorGuardianRecord =
    priorGuardianRecord !== null && typeof priorGuardianRecord === "object";

  // 3. Read pairing code with ETag and consume atomically via If-Match CAS
  const pairingPath = `/pairing_codes/${victimUserId}`;
  const { value: currentCodeRec, etag } = await rtdb.get(pairingPath, true);

  if (!currentCodeRec) {
    throw new ApiError(404, "not-found", "No active pairing code found for this Victim User ID.");
  }

  const savedCode = String(currentCodeRec.code || "").trim().toUpperCase();
  const expiresAt = Number(currentCodeRec.expiresAt || 0);
  const victimOwnerUid = String(currentCodeRec.ownerAuthUid || "").trim();

  if (!savedCode || nowMs > expiresAt) {
    await rtdb.putIfMatch(pairingPath, null, etag).catch(() => {});
    throw new ApiError(408, "deadline-exceeded", "Pairing code has expired. Ask the victim to generate a new code.");
  }

  if (victimOwnerUid && victimOwnerUid === callerUid) {
    throw new ApiError(400, "invalid-argument", "Victim and guardian accounts must be on separate devices.");
  }

  if (savedCode !== pairingCode) {
    await recordFailedPairingAttempt(rtdb, victimUserId, callerUid, nowMs);
    throw new ApiError(403, "permission-denied", "Invalid pairing code.");
  }

  // Consume atomically: only one concurrent caller can win this ETag CAS
  const consumeRes = await rtdb.putIfMatch(pairingPath, null, etag);
  if (!consumeRes.committed) {
    throw new ApiError(
      409,
      "aborted",
      "Pairing code was already redeemed or changed. Ask the victim for a new code."
    );
  }

  let authWriteUncertain = false;
  let wroteAuth = false;
  let authWrittenEtag = null;
  let guardianWriteUncertain = false;
  let wroteGuardian = false;
  let guardianWrittenEtag = null;

  const pairingRequestId = crypto.randomUUID();
  const newGuardianRecord = {
    guardianUserId,
    victimUserId,
    deviceId,
    token,
    ownerAuthUid: callerUid,
    linkedAt: nowMs,
    pairingRequestId,
  };

  try {
    if (!hadPriorAuth) {
      authWriteUncertain = true;
      const authRes = await rtdb.putIfMatch(authPath, true, priorAuthEtag || "null_etag");
      authWriteUncertain = false;
      if (!authRes.committed) {
        throw new ApiError(
          409,
          "aborted",
          "Guardian authorization was modified concurrently. Please ask the victim for a new pairing code."
        );
      }
      wroteAuth = true;
      authWrittenEtag = authRes.etag || null;
    }

    guardianWriteUncertain = true;
    const guardianRes = await rtdb.putIfMatch(
      guardianPath,
      newGuardianRecord,
      priorGuardianEtag || "null_etag"
    );
    guardianWriteUncertain = false;
    if (!guardianRes.committed) {
      throw new ApiError(
        409,
        "aborted",
        "Guardian device record was modified concurrently. Please ask the victim for a new pairing code."
      );
    }
    wroteGuardian = true;
    guardianWrittenEtag = guardianRes.etag || null;

    await rtdb.del(attemptPath).catch(() => {});
  } catch (err) {
    // Conditional ETag rollback:
    // 1. Never roll back a write known to have failed its ETag comparison (committed: false).
    // 2. For uncertain guardian writes, verify exact per-request `pairingRequestId` ownership.
    // 3. For `authorized_guardians` (boolean `true`), only roll back when this request holds
    //    the exact `authWrittenEtag` from a confirmed write; never delete `true` on uncertain ownership.
    if (wroteGuardian || guardianWriteUncertain) {
      try {
        let rollbackEtag = wroteGuardian ? guardianWrittenEtag : null;
        if (!rollbackEtag) {
          const { value: curG, etag: curGEtag } = await rtdb.get(guardianPath, true);
          if (
            curG &&
            typeof curG === "object" &&
            curG.pairingRequestId === pairingRequestId &&
            curGEtag
          ) {
            rollbackEtag = curGEtag;
          }
        }
        if (rollbackEtag) {
          await rtdb.putIfMatch(
            guardianPath,
            hadPriorGuardianRecord ? priorGuardianRecord : null,
            rollbackEtag
          );
        }
      } catch {
        // Best-effort conditional rollback; never force-overwrite on ETag mismatch
      }
    }

    if (wroteAuth && !hadPriorAuth && authWrittenEtag) {
      try {
        await rtdb.putIfMatch(authPath, null, authWrittenEtag);
      } catch {
        // Best-effort conditional rollback; never force-delete on ETag mismatch
      }
    }

    if (err instanceof ApiError) {
      throw err;
    }
    throw new ApiError(
      500,
      "internal",
      "Failed to finalize guardian linking. Please ask the victim to generate a new pairing code."
    );
  }

  return jsonResponse(200, {
    success: true,
    message: `Linked as Guardian for ${victimUserId}`,
    guardianKey,
  });
}

/**
 * POST /guardian/revoke
 * Revokes guardian device token(s) and `authorized_guardians` read permission.
 * Callable by the guardian themselves or the victim owner.
 */
async function handleGuardianRevoke(callerUid, body, deps) {
  const victimUserId = validateSafeId(body.victimUserId, "Victim User ID");
  const targetDeviceId = body.deviceId ? validateSafeId(body.deviceId, "Device ID") : "";
  const targetGuardianUserId = body.guardianUserId
    ? validateSafeId(body.guardianUserId, "Guardian User ID")
    : "";
  const targetGuardianAuthUid = String(body.targetGuardianAuthUid || "").trim();
  const rtdb = deps.rtdb;

  const victimOwnerUid = String((await rtdb.get(`/user_owners/${victimUserId}`)) || "").trim();
  const isVictimOwner = Boolean(victimOwnerUid && victimOwnerUid === callerUid);

  let revokeAuthUid = callerUid;
  if (isVictimOwner) {
    if (targetGuardianAuthUid) {
      revokeAuthUid = targetGuardianAuthUid;
    } else if (targetGuardianUserId && targetDeviceId) {
      const ownerOfKey = await rtdb.get(
        `/guardians/${victimUserId}/${targetGuardianUserId}_${targetDeviceId}/ownerAuthUid`
      );
      revokeAuthUid = String(ownerOfKey || "").trim();
    } else {
      throw new ApiError(
        400,
        "invalid-argument",
        "Victim revocation requires targetGuardianAuthUid or guardianUserId + deviceId."
      );
    }
  }

  const guardiansMap = (await rtdb.get(`/guardians/${victimUserId}`)) || {};
  const keysToRemove = [];
  let remainingForUid = 0;

  for (const [key, rec] of Object.entries(guardiansMap)) {
    if (!rec || typeof rec !== "object") continue;
    const ownerUid = String(rec.ownerAuthUid || "").trim();
    const matchesSpecificKey =
      targetGuardianUserId && targetDeviceId && key === `${targetGuardianUserId}_${targetDeviceId}`;

    if (ownerUid === revokeAuthUid) {
      if (!targetDeviceId || matchesSpecificKey || !isVictimOwner) {
        keysToRemove.push(key);
      } else {
        remainingForUid++;
      }
    }
  }

  if (!isVictimOwner && keysToRemove.length === 0) {
    const authVal = await rtdb.get(`/authorized_guardians/${victimUserId}/${callerUid}`);
    if (authVal !== true) {
      throw new ApiError(403, "permission-denied", "You are not authorized to revoke this guardian.");
    }
  }

  const ops = keysToRemove.map((k) => rtdb.del(`/guardians/${victimUserId}/${k}`));
  if (revokeAuthUid && remainingForUid === 0) {
    ops.push(rtdb.del(`/authorized_guardians/${victimUserId}/${revokeAuthUid}`));
  }
  await Promise.all(ops);

  return jsonResponse(200, {
    success: true,
    removedDevices: keysToRemove.length,
    revokedReadAccess: remainingForUid === 0,
  });
}

function requireAudioDb(env, overrides) {
  const audioDb = overrides?.audioDb || env?.AUDIO_DB;
  if (!audioDb) {
    throw new ApiError(500, "server-misconfigured", "AUDIO_DB D1 binding is not configured.");
  }
  return audioDb;
}

function normalizeAudioBytes(rawBlob) {
  if (rawBlob instanceof Uint8Array) return rawBlob;
  if (rawBlob instanceof ArrayBuffer) return new Uint8Array(rawBlob);
  if (ArrayBuffer.isView(rawBlob)) {
    return new Uint8Array(rawBlob.buffer, rawBlob.byteOffset, rawBlob.byteLength);
  }
  if (Array.isArray(rawBlob)) return new Uint8Array(rawBlob);
  throw new ApiError(500, "internal", "Stored audio blob has unsupported format.");
}

async function handleAudioUpload(callerUid, request, url, deps) {
  const victimUserId = validateSafeId(
    url.searchParams.get("victimUserId") || request.headers.get("X-Victim-User-Id"),
    "victimUserId"
  );
  const sessionId = validateSessionId(
    url.searchParams.get("sessionId") || request.headers.get("X-Session-Id")
  );
  const filename = validateAudioFilename(
    url.searchParams.get("filename") || request.headers.get("X-Filename")
  );

  const rawContentType = (request.headers.get("Content-Type") || "").split(";")[0].trim().toLowerCase();
  if (!["audio/mp4", "audio/m4a", "audio/aac"].includes(rawContentType)) {
    throw new ApiError(415, "unsupported-media-type", "Content-Type must be audio/mp4.");
  }

  const contentLength = Number(request.headers.get("Content-Length") || 0);
  if (contentLength > MAX_AUDIO_BYTES) {
    throw new ApiError(413, "payload-too-large", "Audio recording exceeds 1.5 MB limit.");
  }

  // Verify caller owns victimUserId via /user_owners/{victimUserId}
  const ownerUid = await deps.rtdb.get(`/user_owners/${victimUserId}`);
  if (!ownerUid || ownerUid !== callerUid) {
    throw new ApiError(403, "permission-denied", "Caller does not own this victimUserId.");
  }

  let arrayBuf;
  try {
    arrayBuf = await request.arrayBuffer();
  } catch {
    throw new ApiError(400, "invalid-argument", "Unable to read audio binary body.");
  }

  const audioBytes = new Uint8Array(arrayBuf);
  if (audioBytes.byteLength === 0) {
    throw new ApiError(400, "invalid-argument", "Audio payload is empty.");
  }
  if (audioBytes.byteLength > MAX_AUDIO_BYTES) {
    throw new ApiError(413, "payload-too-large", "Audio recording exceeds 1.5 MB limit.");
  }

  const nowMs = deps.nowMs();
  const insertResult = await deps.audioDb
    .prepare(
      `INSERT INTO emergency_audio (victim_user_id, session_id, filename, content_type, size_bytes, audio_blob, created_at)
       VALUES (?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(victim_user_id, session_id, filename) DO NOTHING`
    )
    .bind(victimUserId, sessionId, filename, "audio/mp4", audioBytes.byteLength, audioBytes, nowMs)
    .run();

  const stored = await deps.audioDb
    .prepare(
      `SELECT id, size_bytes FROM emergency_audio WHERE victim_user_id = ? AND session_id = ? AND filename = ? LIMIT 1`
    )
    .bind(victimUserId, sessionId, filename)
    .first();

  if (!stored) {
    throw new ApiError(500, "storage-failed", "Failed to confirm emergency audio storage in D1.");
  }

  const inserted = Number(insertResult?.meta?.changes ?? 0) > 0;
  const downloadPath =
    `/audio/download?victimUserId=${encodeURIComponent(victimUserId)}` +
    `&sessionId=${encodeURIComponent(sessionId)}` +
    `&filename=${encodeURIComponent(filename)}`;

  return jsonResponse(200, {
    success: true,
    alreadyUploaded: !inserted,
    victimUserId,
    sessionId,
    filename,
    sizeBytes: Number(stored.size_bytes ?? audioBytes.byteLength),
    storagePath: `d1://emergency_audio/${victimUserId}/${sessionId}/${filename}`,
    downloadPath,
  });
}

async function handleAudioDownload(callerUid, url, deps) {
  const victimUserId = validateSafeId(url.searchParams.get("victimUserId"), "victimUserId");
  const sessionId = validateSessionId(url.searchParams.get("sessionId"));
  const filename = validateAudioFilename(url.searchParams.get("filename"));

  const [ownerUid, isAuthorizedGuardian] = await Promise.all([
    deps.rtdb.get(`/user_owners/${victimUserId}`),
    deps.rtdb.get(`/authorized_guardians/${victimUserId}/${callerUid}`),
  ]);

  if (ownerUid !== callerUid && isAuthorizedGuardian !== true) {
    throw new ApiError(403, "permission-denied", "Not authorized to access this emergency recording.");
  }

  const row = await deps.audioDb
    .prepare(
      `SELECT content_type, size_bytes, audio_blob
       FROM emergency_audio
       WHERE victim_user_id = ? AND session_id = ? AND filename = ?
       LIMIT 1`
    )
    .bind(victimUserId, sessionId, filename)
    .first();

  if (!row || row.audio_blob == null) {
    throw new ApiError(404, "not-found", "Emergency audio recording not found.");
  }

  const audioBytes = normalizeAudioBytes(row.audio_blob);
  return new Response(audioBytes, {
    status: 200,
    headers: {
      "Content-Type": row.content_type || "audio/mp4",
      "Content-Length": String(audioBytes.byteLength),
      "Cache-Control": "private, no-store",
      "Content-Disposition": `inline; filename="${filename}"`,
    },
  });
}

export async function handleRequest(request, env, overrides = {}) {
  const url = new URL(request.url);
  const path = url.pathname.replace(/\/+$/, "") || "/";

  if (request.method === "GET" && path === "/health") {
    return jsonResponse(200, { ok: true, service: "emergency-sos-worker" });
  }

  const isAudioUpload = request.method === "POST" && path === "/audio/upload";
  const isAudioDownload = request.method === "GET" && path === "/audio/download";

  if (!isAudioDownload && request.method !== "POST") {
    return jsonResponse(405, { success: false, code: "method-not-allowed", message: "Method not allowed." });
  }

  try {
    const projectId = env.FIREBASE_PROJECT_ID;
    const databaseUrl = env.FIREBASE_DATABASE_URL;
    if (!projectId || !databaseUrl) {
      throw new ApiError(500, "server-misconfigured", "FIREBASE_PROJECT_ID or FIREBASE_DATABASE_URL missing.");
    }

    const idToken = extractBearerToken(request);
    const verifyFn = overrides.verifyIdToken || verifyFirebaseIdToken;
    const { uid: callerUid } = await verifyFn(idToken, projectId, overrides.authOptions);

    const accessToken = overrides.accessToken || (await getGoogleAccessToken(env, overrides.fetchImpl));
    const rtdb = overrides.rtdb || new RtdbClient(databaseUrl, accessToken, overrides.fetchImpl);
    const deps = {
      rtdb,
      accessToken,
      sendFcm: overrides.sendFcm || sendMulticastFcmV1,
      nowMs: overrides.nowMs || (() => Date.now()),
    };

    if (isAudioUpload) {
      deps.audioDb = requireAudioDb(env, overrides);
      return await handleAudioUpload(callerUid, request, url, deps);
    }
    if (isAudioDownload) {
      deps.audioDb = requireAudioDb(env, overrides);
      return await handleAudioDownload(callerUid, url, deps);
    }

    const body = await parseJsonBody(request);

    if (path === "/sos/notify") {
      return await handleSosNotify(callerUid, body, env, deps);
    }
    if (path === "/guardian/link") {
      return await handleGuardianLink(callerUid, body, deps);
    }
    if (path === "/guardian/revoke") {
      return await handleGuardianRevoke(callerUid, body, deps);
    }

    return jsonResponse(404, { success: false, code: "not-found", message: "Unknown endpoint." });
  } catch (err) {
    if (err instanceof ApiError) {
      return jsonResponse(err.status, {
        success: false,
        code: err.code,
        message: err.message,
      });
    }
    console.error("Unhandled worker error:", err?.message || "unknown");
    return jsonResponse(500, {
      success: false,
      code: "internal",
      message: "Internal server error.",
    });
  }
}

export default {
  fetch(request, env) {
    return handleRequest(request, env);
  },
};
