package com.orchestrator.server.db

/**
 * The database's tables, as a list of migrations. Each runs once, in order, and the database
 * remembers how many have run (SQLite's user_version); never edit one that has been released,
 * add another.
 */
object Schema {
    private val migrations: List<String> = listOf(
        // 1: accounts, sign-ins, settings; devices, and what's waiting for each (sealed: only the device can read it).
        """
        CREATE TABLE users (
            id TEXT PRIMARY KEY,
            username TEXT NOT NULL UNIQUE COLLATE NOCASE,
            display_name TEXT NOT NULL,
            password_hash TEXT,
            role TEXT NOT NULL,
            break_glass INTEGER NOT NULL DEFAULT 0,
            disabled INTEGER NOT NULL DEFAULT 0,
            oidc_issuer TEXT,
            oidc_subject TEXT,
            email TEXT,
            oidc_groups TEXT NOT NULL DEFAULT '',
            created_at INTEGER NOT NULL,
            last_login_at INTEGER,
            must_change_password INTEGER NOT NULL DEFAULT 0,
            password_set_by_admin_at INTEGER,
            UNIQUE (oidc_issuer, oidc_subject)
        );
        CREATE TABLE sessions (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            kind TEXT NOT NULL,
            name TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            last_seen_at INTEGER NOT NULL,
            expires_at INTEGER NOT NULL
        );
        CREATE INDEX sessions_user ON sessions(user_id);
        CREATE TABLE settings (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        );
        CREATE TABLE user_settings (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            key TEXT NOT NULL,
            value TEXT NOT NULL,
            PRIMARY KEY (user_id, key)
        );
        CREATE TABLE devices (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            session_id TEXT NOT NULL UNIQUE REFERENCES sessions(id) ON DELETE CASCADE,
            name TEXT NOT NULL,
            kind TEXT NOT NULL,
            model TEXT NOT NULL DEFAULT '',
            public_key TEXT NOT NULL,
            capabilities TEXT NOT NULL DEFAULT '',
            created_at INTEGER NOT NULL,
            last_seen_at INTEGER NOT NULL,
            battery_level INTEGER,
            battery_charging INTEGER NOT NULL DEFAULT 0
        );
        CREATE INDEX devices_user ON devices(user_id);
        CREATE TABLE messages (
            id TEXT PRIMARY KEY,
            to_device TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
            from_device TEXT,
            from_name TEXT NOT NULL DEFAULT '',
            sent_at INTEGER NOT NULL,
            expires_at INTEGER NOT NULL,
            collapse_key TEXT,
            sealed TEXT NOT NULL
        );
        CREATE INDEX messages_to ON messages(to_device, sent_at)
        """,
        // 2: files on their way (encrypted; only sizes are known here), who's still to collect each; people's names
        // on the Matrix server, kept even when the account goes (so without a reference) and never given to anyone else.
        // Messages get a number that only goes up, so a live line can say where it is in the queue.
        """
        ALTER TABLE users ADD COLUMN oidc_username TEXT;
        ALTER TABLE users ADD COLUMN identity_at INTEGER;
        UPDATE users SET identity_at = last_login_at WHERE oidc_subject IS NOT NULL;
        CREATE TABLE files (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            from_device TEXT,
            size INTEGER NOT NULL,
            created_at INTEGER NOT NULL,
            expires_at INTEGER NOT NULL,
            complete INTEGER NOT NULL DEFAULT 0
        );
        CREATE INDEX files_user ON files(user_id);
        CREATE TABLE file_receivers (
            file_id TEXT NOT NULL REFERENCES files(id) ON DELETE CASCADE,
            device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
            PRIMARY KEY (file_id, device_id)
        );
        CREATE INDEX file_receivers_device ON file_receivers(device_id);
        CREATE TABLE matrix_names (
            localpart TEXT PRIMARY KEY,
            user_id TEXT NOT NULL UNIQUE,
            created_at INTEGER NOT NULL
        );
        CREATE TABLE messages_2 (
            seq INTEGER PRIMARY KEY AUTOINCREMENT,
            id TEXT NOT NULL UNIQUE,
            to_device TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
            from_device TEXT,
            from_name TEXT NOT NULL DEFAULT '',
            sent_at INTEGER NOT NULL,
            expires_at INTEGER NOT NULL,
            collapse_key TEXT,
            sealed TEXT NOT NULL
        );
        INSERT INTO messages_2 (id, to_device, from_device, from_name, sent_at, expires_at, collapse_key, sealed)
            SELECT id, to_device, from_device, from_name, sent_at, expires_at, collapse_key, sealed FROM messages ORDER BY sent_at, rowid;
        DROP TABLE messages;
        ALTER TABLE messages_2 RENAME TO messages;
        CREATE INDEX messages_to ON messages(to_device, seq);
        CREATE INDEX messages_expiry ON messages(expires_at);
        CREATE INDEX sessions_expiry ON sessions(expires_at)
        """,
    )

    /** Up to [to] migrations, for tests of an older database being brought up to date. */
    fun migrate(db: Database, to: Int = migrations.size) = db.blockingTx {
        val current = long("PRAGMA user_version").toInt()
        require(current <= migrations.size) {
            "This database was made by a newer SuperAwesomeMagicalOrchestrator server (schema $current); update the server"
        }
        migrations.take(to).drop(current).forEach { migration ->
            migration.split(";").map { it.trim() }.filter { it.isNotEmpty() }.forEach(::execute)
        }
        execute("PRAGMA user_version = ${maxOf(current, to)}")
    }
}
