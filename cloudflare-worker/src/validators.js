const VALID_ID_REGEX = /^[A-Za-z0-9_-]{1,64}$/;
const VALID_SESSION_REGEX = /^[A-Za-z0-9_-]{3,80}$/;
const VALID_PAIRING_CODE_REGEX = /^[A-Z0-9]{4,12}$/;
const VALID_AUDIO_FILENAME_REGEX = /^[A-Za-z0-9._-]{4,120}\.m4a$/;
const ILLEGAL_RTDB_CHARS_REGEX = /[.#$\[\]/\s\x00-\x1f]/;

export class ApiError extends Error {
  constructor(status, code, message) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

export function validateSafeId(rawValue, fieldName) {
  const value = String(rawValue ?? "").trim();
  if (!value) {
    throw new ApiError(400, "invalid-argument", `${fieldName} is required.`);
  }
  if (ILLEGAL_RTDB_CHARS_REGEX.test(value) || !VALID_ID_REGEX.test(value)) {
    throw new ApiError(
      400,
      "invalid-argument",
      `${fieldName} contains invalid characters. Use letters, numbers, '_' or '-' only.`
    );
  }
  return value;
}

export function validateSessionId(rawValue) {
  const value = String(rawValue ?? "").trim();
  if (!value || ILLEGAL_RTDB_CHARS_REGEX.test(value) || !VALID_SESSION_REGEX.test(value)) {
    throw new ApiError(400, "invalid-argument", "Invalid or missing SOS sessionId.");
  }
  return value;
}

export function validatePairingCode(rawValue) {
  const value = String(rawValue ?? "").trim().toUpperCase();
  if (!value || !VALID_PAIRING_CODE_REGEX.test(value)) {
    throw new ApiError(400, "invalid-argument", "Invalid pairing code format.");
  }
  return value;
}

export function validateFcmToken(rawValue) {
  const value = String(rawValue ?? "").trim();
  if (!value || value.length < 20 || value.length > 4096 || /\s/.test(value)) {
    throw new ApiError(400, "invalid-argument", "Valid FCM registration token is required.");
  }
  return value;
}

export function validateAudioFilename(rawValue) {
  const value = String(rawValue ?? "").trim();
  if (!value || value.includes("..") || !VALID_AUDIO_FILENAME_REGEX.test(value)) {
    throw new ApiError(400, "invalid-argument", "Valid .m4a audio filename is required.");
  }
  return value;
}
