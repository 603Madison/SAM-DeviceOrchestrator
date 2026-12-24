package com.orchestrator.server

import com.orchestrator.server.db.Database
import com.orchestrator.server.db.Schema
import org.junit.Assert.assertEquals
import org.junit.Test

class SchemaTest {
    @Test
    fun `a 0_1 database is brought up to date with everything still in it`() {
        val db = Database.inMemory()
        Schema.migrate(db, to = 1)
        db.blockingTx {
            update("INSERT INTO users (id, username, display_name, role, oidc_issuer, oidc_subject, created_at, last_login_at) VALUES ('u', 'maddie', 'Maddie', 'USER', 'i', 's', 1, 7)")
            update("INSERT INTO sessions (id, user_id, kind, name, created_at, last_seen_at, expires_at) VALUES ('s', 'u', 'APP', 'Phone', 1, 1, 9)")
            update("INSERT INTO devices (id, user_id, session_id, name, kind, public_key, created_at, last_seen_at) VALUES ('d', 'u', 's', 'Phone', 'ANDROID', 'k', 1, 1)")
            listOf("late" to 5, "early" to 2).forEach { (id, at) ->
                update("INSERT INTO messages (id, to_device, sent_at, expires_at, sealed) VALUES (?, 'd', ?, 99, '{}')", id, at)
            }
        }
        Schema.migrate(db)
        db.blockingTx {
            assertEquals(listOf("early", "late"), query("SELECT id FROM messages ORDER BY seq") { it.string("id") })
            assertEquals(7L, long("SELECT identity_at FROM users"))
            update("DELETE FROM messages")
            update("INSERT INTO messages (id, to_device, sent_at, expires_at, sealed) VALUES ('new', 'd', 6, 99, '{}')")
            assertEquals("numbers are never used again", 3L, long("SELECT seq FROM messages"))
            // Removing the sign-in still takes the device and its messages with it.
            update("DELETE FROM sessions")
            assertEquals(0L, long("SELECT COUNT(*) FROM messages") + long("SELECT COUNT(*) FROM devices"))
        }
    }
}
