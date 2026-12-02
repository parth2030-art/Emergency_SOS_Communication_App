const { onValueWritten } = require("firebase-functions/v2/database");
const { onCall, HttpsError } = require("firebase-functions/v2/https");
const logger = require("firebase-functions/logger");
const admin = require("firebase-admin");

admin.initializeApp();

const MAX_PAIRING_ATTEMPTS = 5;
const PAIRING_ATTEMPT_WINDOW_MS = 10 * 60 * 1000;
const PAIRING_LOCKOUT_MS = 5 * 60 * 1000;
const VALID_ID_REGEX = /^[A-Za-z0-9_-]{1,64}$/;
const ILLEGAL_RTDB_CHARS_REGEX = /[.#$\[\]/\s\x00-\x1f]/;

/**
 * Validates user/device identifiers before using them in RTDB paths.
 * Accepts SosStateManager's `user_<8-hex>` format and legacy/custom safe IDs.
 */
function validateSafeId(rawValue, fieldName) {
  const value = String(rawValue || "").trim();
  if (!value) {
    throw new HttpsError("invalid-argument", `${fieldName} is required.`);
  }
  if (ILLEGAL_RTDB_CHARS_REGEX.test(value) || !VALID_ID_REGEX.test(value)) {
    throw new HttpsError(
      "invalid-argument",
      `${fieldName} contains invalid characters. Use letters, numbers, '_' or '-' only.`
    );
  }
  return value;
}

async function recordFailedPairingAttempt(db, victimUserId, guardianAuthUid) {
  const attemptRef = db.ref(`/pairing_attempts/${victimUserId}/${guardianAuthUid}`);
  const now = Date.now();
  await attemptRef.transaction((current) => {
    if (!current || now - Number(current.windowStart || 0) > PAIRING_ATTEMPT_WINDOW_MS) {
      return {
        count: 1,
        windowStart: now,
        lockedUntil: 0,
      };
    }
    const nextCount = Number(current.count || 0) + 1;
    return {
      count: nextCount,
      windowStart: Number(current.windowStart || now),
      lockedUntil: nextCount >= MAX_PAIRING_ATTEMPTS ? now + PAIRING_LOCKOUT_MS : 0,
    };
  });
}

/**
 * Triggers when /sos_locations/{userId} is written.
 * Sends a high-priority data-only FCM notification to explicitly linked guardians
 * once per SOS session when status transitions to SOS_ACTIVE.
 */
exports.sendSosAlertToGuardians = onValueWritten(
  {
    ref: "/sos_locations/{userId}",
    region: "us-central1",
  },
  async (event) => {
    const userId = event.params.userId;
    const before = event.data.before ? event.data.before.val() : null;
    const after = event.data.after ? event.data.after.val() : null;

    if (!after) {
      return null;
    }

    const status = String(after.status || "").toUpperCase();
    const sessionId = String(after.sessionId || "").trim();

    if (status !== "SOS_ACTIVE" || !sessionId) {
      return null;
    }

    // Fast path: if previous state already had SOS_ACTIVE for the same session, skip.
    if (
      before &&
      String(before.status || "").toUpperCase() === "SOS_ACTIVE" &&
      String(before.sessionId || "").trim() === sessionId
    ) {
      return null;
    }

    const db = admin.database();

    // Atomic deduplication lock per (userId, sessionId) so rapid GPS updates never send duplicate alerts.
    const sentRef = db.ref(`/sos_notifications_sent/${userId}/${sessionId}`);
    const txResult = await sentRef.transaction((current) => {
      if (current !== null) {
        return; // Abort transaction: already sent for this session
      }
      return {
        sentAt: admin.database.ServerValue.TIMESTAMP,
        status: "PROCESSING",
      };
    });

    if (!txResult.committed) {
      logger.info(`Duplicate SOS alert suppressed for ${userId}/${sessionId}`);
      return null;
    }

    let fcmSent = false;

    try {
      // Collect victim's own device tokens to avoid ever notifying the sender device
      const victimDevicesSnap = await db.ref(`/users/${userId}/devices`).once("value");
      const victimTokens = new Set();
      victimDevicesSnap.forEach((child) => {
        const t = child.child("token").val();
        if (typeof t === "string" && t.trim()) {
          victimTokens.add(t.trim());
        }
      });

      // Fetch ONLY explicitly linked guardians under /guardians/{userId}
      const guardiansSnap = await db.ref(`/guardians/${userId}`).once("value");
      if (!guardiansSnap.exists()) {
        logger.warn(`No linked guardians found under /guardians/${userId} for session ${sessionId}`);
        await sentRef.update({ status: "NO_GUARDIANS" }).catch(() => {});
        return null;
      }

      const tokenEntries = [];
      const seenTokens = new Set();
      guardiansSnap.forEach((guardianChild) => {
        const token = guardianChild.child("token").val();
        const guardianKey = guardianChild.key;
        if (
          typeof token === "string" &&
          token.trim() &&
          !victimTokens.has(token.trim()) &&
          !seenTokens.has(token.trim())
        ) {
          seenTokens.add(token.trim());
          tokenEntries.push({ guardianKey, token: token.trim() });
        }
      });

      if (tokenEntries.length === 0) {
        logger.warn(`Linked guardians for ${userId} have no valid target tokens.`);
        await sentRef.update({ status: "NO_VALID_TOKENS" }).catch(() => {});
        return null;
      }

      const tokens = tokenEntries.map((e) => e.token);
      const message = {
        tokens,
        android: {
          priority: "high",
          ttl: 300 * 1000,
        },
        data: {
          senderUserId: String(userId),
          sosSessionId: String(sessionId),
          role: "guardian",
          title: "🚨 Emergency SOS Alert",
          body: `Emergency SOS activated by ${userId}. Tap to view live location & route.`,
          timestamp: String(after.timestamp || Date.now()),
        },
      };

      const response = await admin.messaging().sendEachForMulticast(message);
      fcmSent = true;
      logger.info(
        `SOS FCM sent for ${userId}/${sessionId}: success=${response.successCount}, failure=${response.failureCount}`
      );

      // Post-send cleanup & status recording (must never remove deduplication lock)
      try {
        const cleanupPromises = [];
        response.responses.forEach((resp, idx) => {
          if (!resp.success && resp.error) {
            const code = resp.error.code || "";
            logger.error(`FCM send failed for token[${idx}]: ${code} - ${resp.error.message}`);
            if (
              code === "messaging/registration-token-not-registered" ||
              code === "messaging/invalid-registration-token"
            ) {
              const staleKey = tokenEntries[idx].guardianKey;
              cleanupPromises.push(db.ref(`/guardians/${userId}/${staleKey}`).remove());
            }
          }
        });
        await Promise.all(cleanupPromises);

        await sentRef.update({
          status: "SENT",
          successCount: response.successCount,
          failureCount: response.failureCount,
        });
      } catch (postSendError) {
        logger.warn(
          `Post-send status/cleanup error for ${userId}/${sessionId} (lock preserved):`,
          postSendError
        );
      }

      return null;
    } catch (error) {
      logger.error(`Error sending SOS FCM for ${userId}/${sessionId}:`, error);
      // Only release lock if FCM send was NOT executed yet
      if (!fcmSent) {
        await sentRef.remove().catch(() => {});
      }
      throw error;
    }
  }
);

/**
 * Atomically validates and consumes a victim-generated temporary pairing code,
 * rate-limits failed attempts, and authorizes the calling guardian device.
 */
exports.linkGuardianWithPairingCode = onCall(
  { region: "us-central1" },
  async (request) => {
    if (!request.auth || !request.auth.uid) {
      throw new HttpsError("unauthenticated", "Authentication is required to link as a guardian.");
    }

    const guardianAuthUid = request.auth.uid;
    const data = request.data || {};
    const victimUserId = validateSafeId(data.victimUserId, "Victim User ID");
    const guardianUserId = validateSafeId(data.guardianUserId, "Guardian User ID");
    const deviceId = validateSafeId(data.deviceId, "Device ID");
    const pairingCode = String(data.pairingCode || "").trim().toUpperCase();
    const token = String(data.token || "").trim();

    if (!pairingCode || !token) {
      throw new HttpsError("invalid-argument", "Pairing code and FCM token are required.");
    }

    if (victimUserId.toLowerCase() === guardianUserId.toLowerCase()) {
      throw new HttpsError("invalid-argument", "Cannot link a device to its own User ID.");
    }

    const db = admin.database();
    const attemptRef = db.ref(`/pairing_attempts/${victimUserId}/${guardianAuthUid}`);
    const attemptSnap = await attemptRef.once("value");
    if (attemptSnap.exists()) {
      const lockedUntil = Number(attemptSnap.child("lockedUntil").val() || 0);
      if (lockedUntil > Date.now()) {
        throw new HttpsError(
          "resource-exhausted",
          "Too many failed pairing attempts. Please wait a few minutes before retrying."
        );
      }
    }

    const pairingRef = db.ref(`/pairing_codes/${victimUserId}`);
    let txFailureReason = null;

    const txResult = await pairingRef.transaction((current) => {
      txFailureReason = null;
      if (current === null) {
        txFailureReason = "NOT_FOUND";
        return; // Abort transaction
      }

      const savedCode = String(current.code || "").trim().toUpperCase();
      const expiresAt = Number(current.expiresAt || 0);
      const victimOwnerUid = String(current.ownerAuthUid || "").trim();

      if (!savedCode || Date.now() > expiresAt) {
        txFailureReason = "EXPIRED";
        return null; // Atomically remove expired code
      }

      if (victimOwnerUid && victimOwnerUid === guardianAuthUid) {
        txFailureReason = "SAME_OWNER";
        return; // Abort without consuming
      }

      if (savedCode !== pairingCode) {
        txFailureReason = "INVALID_CODE";
        return; // Abort without consuming
      }

      // Valid pairing code: consume atomically so only one guardian can redeem it
      return null;
    });

    if (txFailureReason === "EXPIRED") {
      throw new HttpsError("deadline-exceeded", "Pairing code has expired. Ask the victim to generate a new code.");
    }
    if (txFailureReason === "NOT_FOUND") {
      throw new HttpsError("not-found", "No active pairing code found for this Victim User ID.");
    }
    if (txFailureReason === "SAME_OWNER") {
      throw new HttpsError("invalid-argument", "Victim and guardian accounts must be on separate devices.");
    }
    if (txFailureReason === "INVALID_CODE") {
      await recordFailedPairingAttempt(db, victimUserId, guardianAuthUid);
      throw new HttpsError("permission-denied", "Invalid pairing code.");
    }
    if (!txResult.committed) {
      throw new HttpsError(
        "aborted",
        "Pairing code was already redeemed or changed. Ask the victim for a new code."
      );
    }

    const guardianKey = `${guardianUserId}_${deviceId}`;
    const authGuardianRef = db.ref(`/authorized_guardians/${victimUserId}/${guardianAuthUid}`);
    const guardianRecordRef = db.ref(`/guardians/${victimUserId}/${guardianKey}`);

    try {
      await Promise.all([
        authGuardianRef.set(true),
        guardianRecordRef.set({
          guardianUserId,
          victimUserId,
          deviceId,
          token,
          ownerAuthUid: guardianAuthUid,
          linkedAt: admin.database.ServerValue.TIMESTAMP,
        }),
        attemptRef.remove().catch(() => {}),
      ]);
    } catch (writeError) {
      logger.error(
        `Failed finalizing guardian link after consuming code for ${victimUserId}/${guardianKey}:`,
        writeError
      );
      // Roll back partial authorization/record safely so no unauthorized access remains
      await Promise.all([
        guardianRecordRef.remove().catch(() => {}),
        authGuardianRef.remove().catch(() => {}),
      ]);
      throw new HttpsError(
        "internal",
        "Failed to finalize guardian linking. Please ask the victim to generate a new pairing code."
      );
    }

    logger.info(`Guardian ${guardianKey} (uid=${guardianAuthUid}) authorized for victim ${victimUserId}`);

    return {
      success: true,
      message: `Linked as Guardian for ${victimUserId}`,
      guardianKey,
    };
  }
);

/**
 * Revokes guardian access and removes both `authorized_guardians` read permission
 * and matching `/guardians/{victimUserId}/{guardianKey}` device token records.
 * Callable by either the guardian themselves or the victim owner.
 */
exports.revokeGuardianAccess = onCall(
  { region: "us-central1" },
  async (request) => {
    if (!request.auth || !request.auth.uid) {
      throw new HttpsError("unauthenticated", "Authentication is required to revoke guardian access.");
    }

    const callerUid = request.auth.uid;
    const data = request.data || {};
    const victimUserId = validateSafeId(data.victimUserId, "Victim User ID");
    const targetDeviceId = data.deviceId ? validateSafeId(data.deviceId, "Device ID") : "";
    const targetGuardianUserId = data.guardianUserId
      ? validateSafeId(data.guardianUserId, "Guardian User ID")
      : "";
    const targetGuardianAuthUid = String(data.targetGuardianAuthUid || "").trim();

    const db = admin.database();
    const victimOwnerSnap = await db.ref(`/user_owners/${victimUserId}`).once("value");
    const victimOwnerUid = String(victimOwnerSnap.val() || "").trim();
    const isVictimOwner = victimOwnerUid && victimOwnerUid === callerUid;

    let revokeAuthUid = callerUid;
    if (isVictimOwner) {
      if (targetGuardianAuthUid) {
        revokeAuthUid = targetGuardianAuthUid;
      } else if (targetGuardianUserId && targetDeviceId) {
        const keySnap = await db
          .ref(`/guardians/${victimUserId}/${targetGuardianUserId}_${targetDeviceId}/ownerAuthUid`)
          .once("value");
        revokeAuthUid = String(keySnap.val() || "").trim();
      } else {
        throw new HttpsError(
          "invalid-argument",
          "Victim revocation requires targetGuardianAuthUid or guardianUserId + deviceId."
        );
      }
    }

    const guardiansRef = db.ref(`/guardians/${victimUserId}`);
    const guardiansSnap = await guardiansRef.once("value");
    const keysToRemove = [];
    let remainingForUid = 0;

    guardiansSnap.forEach((child) => {
      const ownerUid = String(child.child("ownerAuthUid").val() || "").trim();
      const matchesRequestedKey =
        targetGuardianUserId &&
        targetDeviceId &&
        child.key === `${targetGuardianUserId}_${targetDeviceId}`;

      if (ownerUid === revokeAuthUid) {
        if (!targetDeviceId || matchesRequestedKey || !isVictimOwner) {
          keysToRemove.push(child.key);
        } else {
          remainingForUid++;
        }
      }
    });

    if (!isVictimOwner && keysToRemove.length === 0) {
      const authSnap = await db.ref(`/authorized_guardians/${victimUserId}/${callerUid}`).once("value");
      if (!authSnap.exists()) {
        throw new HttpsError("permission-denied", "You are not authorized to revoke this guardian.");
      }
    }

    const ops = keysToRemove.map((k) => guardiansRef.child(k).remove());
    if (revokeAuthUid && remainingForUid === 0) {
      ops.push(db.ref(`/authorized_guardians/${victimUserId}/${revokeAuthUid}`).remove());
    }
    await Promise.all(ops);

    logger.info(
      `Revoked guardian access for ${victimUserId}: removedKeys=${keysToRemove.length}, revokedUid=${
        remainingForUid === 0 ? revokeAuthUid : "none (other devices remain)"
      }`
    );

    return {
      success: true,
      removedDevices: keysToRemove.length,
      revokedReadAccess: remainingForUid === 0,
    };
  }
);
