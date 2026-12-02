-- Migration: Create emergency_audio table for authenticated Cloudflare D1 audio storage
CREATE TABLE IF NOT EXISTS emergency_audio (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    victim_user_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    filename TEXT NOT NULL,
    content_type TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    audio_blob BLOB NOT NULL,
    created_at INTEGER NOT NULL,
    UNIQUE(victim_user_id, session_id, filename)
);

CREATE INDEX IF NOT EXISTS idx_emergency_audio_victim_session
    ON emergency_audio (victim_user_id, session_id);
