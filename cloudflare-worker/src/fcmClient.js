const FCM_REQUEST_TIMEOUT_MS = 8_000;

const UNREGISTERED_ERROR_CODES = new Set([
  "UNREGISTERED",
  "INVALID_ARGUMENT",
]);

function isStaleFcmError(status, bodyJson) {
  if (status === 404) return true;
  const details = bodyJson?.error?.details;
  if (Array.isArray(details)) {
    for (const d of details) {
      if (d?.errorCode === "UNREGISTERED") return true;
    }
  }
  const errStatus = bodyJson?.error?.status;
  const msg = String(bodyJson?.error?.message || "");
  if (errStatus === "NOT_FOUND") return true;
  if (UNREGISTERED_ERROR_CODES.has(errStatus) && /registration token/i.test(msg)) {
    return true;
  }
  return false;
}

const defaultFetch = (input, init) => globalThis.fetch(input, init);

async function sendSingleFcmWithRetry(endpoint, accessToken, payload, fetchImpl = defaultFetch, maxAttempts = 2) {
  let lastResult = null;
  for (let attempt = 1; attempt <= maxAttempts; attempt++) {
    try {
      const resp = await fetchImpl(endpoint, {
        method: "POST",
        headers: {
          Authorization: `Bearer ${accessToken}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify(payload),
        signal: AbortSignal.timeout(FCM_REQUEST_TIMEOUT_MS),
      });

      const bodyJson = await resp.json().catch(() => ({}));
      if (resp.ok) {
        return { success: true, stale: false, messageId: bodyJson.name || null };
      }

      const stale = isStaleFcmError(resp.status, bodyJson);
      lastResult = {
        success: false,
        stale,
        status: resp.status,
        error: bodyJson?.error?.message || `HTTP ${resp.status}`,
      };

      // Do not retry 4xx client/token errors except 429 rate-limit
      if (resp.status < 500 && resp.status !== 429) {
        return lastResult;
      }
    } catch (err) {
      lastResult = {
        success: false,
        stale: false,
        status: 0,
        error: err?.message || "Network error",
      };
    }
  }
  return lastResult;
}

/**
 * Sends a high-priority data-only FCM HTTP v1 message to each guardian token.
 */
export async function sendMulticastFcmV1(
  projectId,
  accessToken,
  tokenEntries,
  dataPayload,
  fetchImpl = defaultFetch
) {
  const endpoint = `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(projectId)}/messages:send`;

  const results = await Promise.all(
    tokenEntries.map(async (entry) => {
      const payload = {
        message: {
          token: entry.token,
          android: {
            priority: "HIGH",
            ttl: "300s",
          },
          data: dataPayload,
        },
      };
      const outcome = await sendSingleFcmWithRetry(endpoint, accessToken, payload, fetchImpl);
      return {
        guardianKey: entry.guardianKey,
        ...outcome,
      };
    })
  );

  let successCount = 0;
  let failureCount = 0;
  const staleGuardianKeys = [];

  for (const r of results) {
    if (r.success) {
      successCount++;
    } else {
      failureCount++;
      if (r.stale) {
        staleGuardianKeys.push(r.guardianKey);
      }
    }
  }

  return {
    successCount,
    failureCount,
    staleGuardianKeys,
    results,
  };
}
