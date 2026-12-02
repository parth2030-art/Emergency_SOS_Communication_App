import { ApiError } from "./validators.js";

const RTDB_TIMEOUT_MS = 10_000;
const defaultFetch = (input, init) => globalThis.fetch(input, init);

/**
 * Lightweight Firebase Realtime Database REST client authenticated via
 * Google Service Account OAuth2 Bearer header.
 * Supports ETag-based atomic compare-and-set (`putIfMatch`).
 */
export class RtdbClient {
  constructor(databaseUrl, accessToken, fetchImpl = defaultFetch) {
    this.baseUrl = String(databaseUrl || "").replace(/\/+$/, "");
    this.accessToken = accessToken;
    this.fetchImpl = fetchImpl;
  }

  buildUrl(path) {
    const cleanPath = path.startsWith("/") ? path : `/${path}`;
    return `${this.baseUrl}${cleanPath}.json`;
  }

  authHeaders(extra = {}) {
    return {
      Authorization: `Bearer ${this.accessToken}`,
      ...extra,
    };
  }

  async get(path, withEtag = false) {
    const headers = this.authHeaders(withEtag ? { "X-Firebase-ETag": "true" } : {});
    const resp = await this.fetchImpl(this.buildUrl(path), {
      method: "GET",
      headers,
      signal: AbortSignal.timeout(RTDB_TIMEOUT_MS),
    });
    if (!resp.ok) {
      throw new ApiError(502, "rtdb-read-failed", `RTDB GET ${path} failed (${resp.status}).`);
    }
    const value = await resp.json();
    const etag = resp.headers.get("ETag");
    return withEtag ? { value, etag } : value;
  }

  async put(path, value) {
    const resp = await this.fetchImpl(this.buildUrl(path), {
      method: "PUT",
      headers: this.authHeaders({ "Content-Type": "application/json" }),
      body: JSON.stringify(value),
      signal: AbortSignal.timeout(RTDB_TIMEOUT_MS),
    });
    if (!resp.ok) {
      throw new ApiError(502, "rtdb-write-failed", `RTDB PUT ${path} failed (${resp.status}).`);
    }
    return resp.json();
  }

  async patch(path, value) {
    const resp = await this.fetchImpl(this.buildUrl(path), {
      method: "PATCH",
      headers: this.authHeaders({ "Content-Type": "application/json" }),
      body: JSON.stringify(value),
      signal: AbortSignal.timeout(RTDB_TIMEOUT_MS),
    });
    if (!resp.ok) {
      throw new ApiError(502, "rtdb-patch-failed", `RTDB PATCH ${path} failed (${resp.status}).`);
    }
    return resp.json();
  }

  async del(path) {
    const resp = await this.fetchImpl(this.buildUrl(path), {
      method: "DELETE",
      headers: this.authHeaders(),
      signal: AbortSignal.timeout(RTDB_TIMEOUT_MS),
    });
    if (!resp.ok) {
      throw new ApiError(502, "rtdb-delete-failed", `RTDB DELETE ${path} failed (${resp.status}).`);
    }
    return true;
  }

  /**
   * Atomic conditional write using RTDB ETag (`If-Match`).
   * Returns `{ committed: true, value }` or `{ committed: false }` on 412 Precondition Failed.
   */
  async putIfMatch(path, value, etag) {
    const resp = await this.fetchImpl(this.buildUrl(path), {
      method: "PUT",
      headers: this.authHeaders({
        "Content-Type": "application/json",
        "If-Match": etag,
      }),
      body: JSON.stringify(value),
      signal: AbortSignal.timeout(RTDB_TIMEOUT_MS),
    });

    if (resp.status === 412) {
      return { committed: false, value: null };
    }
    if (!resp.ok) {
      throw new ApiError(502, "rtdb-cas-failed", `RTDB CAS PUT ${path} failed (${resp.status}).`);
    }
    return {
      committed: true,
      value: await resp.json(),
      etag: resp.headers.get("ETag"),
    };
  }
}
