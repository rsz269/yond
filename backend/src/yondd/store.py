"""Everything the daemon remembers, in one SQLite file. The command line tools open the same file."""

import hashlib
import json
import secrets
import sqlite3
import time
import uuid
from datetime import UTC, datetime
from pathlib import Path

SCHEMA = """
CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS sessions (
    id TEXT PRIMARY KEY,
    cwd TEXT NOT NULL,
    title TEXT,
    updated_at TEXT NOT NULL,
    imported INTEGER NOT NULL DEFAULT 0, -- whether `events` has its history
    open_turns INTEGER NOT NULL DEFAULT 0,
    config TEXT NOT NULL DEFAULT '{}',   -- models, modes and options, as the agent reported them
    deleted INTEGER NOT NULL DEFAULT 0   -- the agent cannot delete sessions, so we remember to hide them
);
CREATE TABLE IF NOT EXISTS events (
    session_id TEXT NOT NULL,
    seq INTEGER NOT NULL,                -- 1, 2, 3... within the session
    ts INTEGER NOT NULL,                 -- epoch milliseconds
    data TEXT NOT NULL,
    PRIMARY KEY (session_id, seq)
);
CREATE TABLE IF NOT EXISTS blobs (       -- pictures in events
    session_id TEXT NOT NULL,
    id TEXT NOT NULL,                    -- the data's SHA-256
    data BLOB NOT NULL,
    PRIMARY KEY (session_id, id)
);
CREATE TABLE IF NOT EXISTS devices (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    token_hash TEXT NOT NULL UNIQUE,
    created_at TEXT NOT NULL,
    last_seen TEXT
);
CREATE TABLE IF NOT EXISTS pairing_codes (code_hash TEXT PRIMARY KEY, expires_at REAL NOT NULL);
"""


def now() -> str:
    return datetime.now(UTC).strftime("%Y-%m-%dT%H:%M:%SZ")


def _hash(secret: str) -> str:
    return hashlib.sha256(secret.encode()).hexdigest()  # enough for random 256-bit secrets


class Store:
    def __init__(self, path: Path | str):
        self.db = sqlite3.connect(path, autocommit=True)
        self.db.row_factory = sqlite3.Row
        self.db.executescript("PRAGMA busy_timeout=5000; PRAGMA journal_mode=WAL; PRAGMA synchronous=NORMAL;" + SCHEMA)
        if "mark" not in [column["name"] for column in self.db.execute("PRAGMA table_info(sessions)")]:
            # The fingerprint of the agent's own record when `events` was last the same.
            self.db.execute("ALTER TABLE sessions ADD COLUMN mark TEXT")
        if "settings" not in [column["name"] for column in self.db.execute("PRAGMA table_info(sessions)")]:
            # What was chosen here for the model and so on, by option id. The agent forgets it when it restarts.
            self.db.execute("ALTER TABLE sessions ADD COLUMN settings TEXT NOT NULL DEFAULT '{}'")
        if "agent" not in [column["name"] for column in self.db.execute("PRAGMA table_info(sessions)")]:
            self.db.execute("ALTER TABLE sessions ADD COLUMN agent TEXT NOT NULL DEFAULT 'agy'")  # the only one until then
        if "title_custom" not in [column["name"] for column in self.db.execute("PRAGMA table_info(sessions)")]:
            self.db.execute("ALTER TABLE sessions ADD COLUMN title_custom INTEGER NOT NULL DEFAULT 0")
        self.db.execute("INSERT OR IGNORE INTO meta VALUES ('server_id', ?)", (str(uuid.uuid4()),))

    def get_meta(self, key: str) -> str | None:
        row = self.db.execute("SELECT value FROM meta WHERE key = ?", (key,)).fetchone()
        return row and row["value"]

    def set_meta(self, key: str, value: str) -> None:
        self.db.execute("INSERT OR REPLACE INTO meta VALUES (?, ?)", (key, value))

    # Sessions

    def session(self, id: str) -> sqlite3.Row | None:
        return self.db.execute("SELECT * FROM sessions WHERE id = ? AND NOT deleted", (id,)).fetchone()

    def sessions(self) -> list[sqlite3.Row]:
        return self.db.execute("SELECT * FROM sessions WHERE NOT deleted ORDER BY updated_at DESC, id").fetchall()

    def add_session(
        self, id: str, cwd: str, agent: str, *, title: str | None = None, updated_at: str | None = None, imported: bool = False
    ) -> None:
        """Adds a session, or brings a known one up to date. A deleted one stays deleted."""
        self.db.execute(
            """INSERT INTO sessions (id, cwd, agent, title, updated_at, imported) VALUES (?, ?, ?, ?, ?, ?)
               ON CONFLICT (id) DO UPDATE SET
                   title = CASE WHEN title_custom THEN title ELSE coalesce(excluded.title, title) END,
                   updated_at = max(excluded.updated_at, updated_at)""",
            (id, cwd, agent, title, updated_at or now(), imported),
        )

    def update_session(self, id: str, **values) -> None:
        for name in values.keys() & {"config", "settings"}:
            values[name] = json.dumps(values[name])
        columns = ", ".join(f"{name} = ?" for name in values)
        self.db.execute(f"UPDATE sessions SET {columns} WHERE id = ?", (*values.values(), id))

    def forget_lost(self, agent: str, there: set[str]) -> None:
        """Drops what the agent no longer has, unless we have it ourselves."""
        lost = [session["id"] for session in self.sessions() if session["agent"] == agent and not session["imported"] and session["id"] not in there]
        self.db.executemany("DELETE FROM sessions WHERE id = ?", [(id,) for id in lost])

    def delete_session(self, id: str) -> None:
        self.clear_events(id)
        self.db.execute("DELETE FROM blobs WHERE session_id = ?", (id,))
        self.db.execute("UPDATE sessions SET deleted = 1, title = NULL, title_custom = 0, config = '{}', open_turns = 0 WHERE id = ?", (id,))

    # Events

    def append(self, session_id: str, update: dict) -> int:
        return self.db.execute(
            """INSERT INTO events (session_id, seq, ts, data)
               VALUES (?1, (SELECT coalesce(max(seq), 0) + 1 FROM events WHERE session_id = ?1), ?2, ?3) RETURNING seq""",
            (session_id, int(time.time() * 1000), json.dumps(update, ensure_ascii=False, separators=(",", ":"))),
        ).fetchall()[0]["seq"]

    def events(self, session_id: str, after: int, limit: int) -> list[sqlite3.Row]:
        return self.db.execute(
            "SELECT seq, ts, data FROM events WHERE session_id = ? AND seq > ? ORDER BY seq LIMIT ?", (session_id, after, limit)
        ).fetchall()

    def has_message(self, id: str, message_id: str) -> bool:
        """Whether the user's message with this id is recorded."""
        query = """
            SELECT 1 FROM events WHERE session_id = ? AND json_extract(data, '$.sessionUpdate') = 'user_message_chunk'
            AND json_extract(data, '$.messageId') = ? LIMIT 1
        """
        return self.db.execute(query, (id, message_id)).fetchone() is not None

    def has_question(self, id: str, request_id: str) -> bool:
        query = """
            SELECT 1 FROM events WHERE session_id = ? AND json_extract(data, '$.sessionUpdate') = '_yond/permission_requested'
            AND json_extract(data, '$.requestId') = ? LIMIT 1
        """
        return self.db.execute(query, (id, request_id)).fetchone() is not None

    def last_seq(self, session_id: str) -> int:
        return self.db.execute("SELECT coalesce(max(seq), 0) FROM events WHERE session_id = ?", (session_id,)).fetchone()[0]

    def replace_events(self, session_id: str, updates: list[dict]) -> None:
        """
        Puts other events in place of what there is. The numbers go on, after an event that tells clients to drop
        what they have, so that those who were away notice too. If there is only more than before, that is all we add,
        and clients need not get everything again.
        """
        last = self.last_seq(session_id)
        known = [json.loads(event["data"]) for event in self.events(session_id, 0, -1)]
        if known and known[0].get("sessionUpdate") == "_yond/history_replaced":
            del known[0]
        if known and updates[: len(known)] == known:
            updates, last = updates[len(known) :], 0
        self.db.execute("BEGIN")
        try:
            if last:
                self.append(session_id, {"sessionUpdate": "_yond/history_replaced"})
                self.db.execute("DELETE FROM events WHERE session_id = ? AND seq <= ?", (session_id, last))
            for update in updates:
                self.append(session_id, update)
        except BaseException:
            self.db.execute("ROLLBACK")
            raise
        self.db.execute("COMMIT")

    def append_all(self, session_id: str, updates: list[dict]) -> None:
        self.db.execute("BEGIN")
        try:
            for update in updates:
                self.append(session_id, update)
        except BaseException:
            self.db.execute("ROLLBACK")
            raise
        self.db.execute("COMMIT")

    def clear_events(self, session_id: str) -> None:
        self.db.execute("DELETE FROM events WHERE session_id = ?", (session_id,))

    def add_blob(self, session_id: str, id: str, data: bytes) -> None:
        self.db.execute("INSERT OR IGNORE INTO blobs VALUES (?, ?, ?)", (session_id, id, data))

    def blob(self, session_id: str, id: str) -> bytes | None:
        row = self.db.execute("SELECT data FROM blobs WHERE session_id = ? AND id = ?", (session_id, id)).fetchone()
        return row and row["data"]

    # Devices

    def create_pairing_code(self, ttl: float = 300) -> str:
        code = secrets.token_urlsafe(16)
        self.db.execute("DELETE FROM pairing_codes WHERE expires_at < ?", (time.time(),))
        self.db.execute("INSERT INTO pairing_codes VALUES (?, ?)", (_hash(code), time.time() + ttl))
        return code

    def pair(self, code: str, name: str) -> str | None:
        """Uses up the code and returns the new device's token."""
        used = self.db.execute("DELETE FROM pairing_codes WHERE code_hash = ? RETURNING expires_at", (_hash(code),)).fetchall()
        if not used or used[0]["expires_at"] < time.time():
            return None
        token = secrets.token_urlsafe(32)
        self.db.execute(
            "INSERT INTO devices (id, name, token_hash, created_at) VALUES (?, ?, ?, ?)", (secrets.token_hex(4), name, _hash(token), now())
        )
        return token

    def device(self, token: str) -> sqlite3.Row | None:
        return self.db.execute("SELECT * FROM devices WHERE token_hash = ?", (_hash(token),)).fetchone()

    def device_exists(self, id: str) -> bool:
        return self.db.execute("SELECT 1 FROM devices WHERE id = ?", (id,)).fetchone() is not None

    def device_seen(self, id: str) -> None:
        self.db.execute("UPDATE devices SET last_seen = ? WHERE id = ?", (now(), id))

    def devices(self) -> list[sqlite3.Row]:
        return self.db.execute("SELECT * FROM devices ORDER BY created_at").fetchall()

    def revoke(self, id: str) -> bool:
        return self.db.execute("DELETE FROM devices WHERE id = ?", (id,)).rowcount > 0
