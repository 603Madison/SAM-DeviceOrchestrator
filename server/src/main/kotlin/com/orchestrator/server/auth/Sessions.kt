package com.orchestrator.server.auth

import com.orchestrator.server.db.Database
import com.orchestrator.server.util.Random
import com.orchestrator.server.util.hex
import com.orchestrator.server.util.sha256
import com.orchestrator.api.SessionInfo
import com.orchestrator.api.SessionKind
import com.orchestrator.api.User

/**
 * Sign-ins. Each is a random token given to the browser (as a cookie) or the app; only its hash
 * is stored, so the database can't be used to sign in. A sign-in lasts while it's used: a month
 * for browsers, a year for the app.
 */
class SessionStore(
    private val db: Database,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Told whenever sign-ins of a person are ended, however that came about: their open lines look again whether they may stay. */
    private val ended: (userId: String) -> Unit = {},
) {
    suspend fun create(userId: String, kind: SessionKind, name: String): String {
        val token = Random.token()
        val now = clock()
        db.tx {
            update(
                "INSERT INTO sessions (id, user_id, kind, name, created_at, last_seen_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                idOf(token), userId, kind, name.take(120).ifBlank { kind.name.lowercase() }, now, now, now + lifetime(kind),
            )
        }
        return token
    }

    /** The user and sign-in for [token], if it's valid; using it keeps it alive. */
    suspend fun resolve(token: String): Pair<User, SessionInfo>? {
        if (token.length !in 20..200) return null
        val id = idOf(token)
        val now = clock()
        return db.tx {
            val found = one(
                """SELECT s.id AS s_id, s.kind, s.name, s.created_at AS s_created, s.last_seen_at, s.expires_at, u.*
                   FROM sessions s JOIN users u ON u.id = s.user_id WHERE s.id = ?""",
                id,
            ) { row ->
                UserStore.toUser(row) to SessionInfo(
                    id = row.string("s_id"),
                    kind = SessionKind.valueOf(row.string("kind")),
                    name = row.string("name"),
                    createdAt = row.long("s_created"),
                    lastSeenAt = row.long("last_seen_at"),
                    expiresAt = row.long("expires_at"),
                    current = true,
                )
            } ?: return@tx null
            val (user, session) = found
            // A browser signed in through single sign-on signs in there again within a month, so a person
            // the identity provider has since removed (or moved out of the group) doesn't stay signed in here.
            val ssoLapsed = session.kind == SessionKind.WEB && user.oidc && now - session.createdAt > SSO_WEB_MAX_MS
            if (session.expiresAt < now || user.disabled || ssoLapsed) {
                update("DELETE FROM sessions WHERE id = ?", id)
                return@tx null
            }
            // Writing on every request isn't needed: every few minutes is plenty.
            if (now - session.lastSeenAt > TOUCH_INTERVAL_MS) {
                update("UPDATE sessions SET last_seen_at = ?, expires_at = ? WHERE id = ?", now, now + lifetime(session.kind), id)
            }
            found
        }
    }

    suspend fun list(userId: String, currentId: String? = null): List<SessionInfo> = db.tx {
        query("SELECT * FROM sessions WHERE user_id = ? AND expires_at > ? ORDER BY last_seen_at DESC", userId, clock()) { row ->
            SessionInfo(
                id = row.string("id"),
                kind = SessionKind.valueOf(row.string("kind")),
                name = row.string("name"),
                createdAt = row.long("created_at"),
                lastSeenAt = row.long("last_seen_at"),
                expiresAt = row.long("expires_at"),
                current = row.string("id") == currentId,
            )
        }
    }

    suspend fun revoke(userId: String, sessionId: String): Boolean =
        (db.tx { update("DELETE FROM sessions WHERE id = ? AND user_id = ?", sessionId, userId) } > 0).also { if (it) ended(userId) }

    suspend fun revokeToken(token: String) {
        val userId = db.tx {
            one("SELECT user_id FROM sessions WHERE id = ?", idOf(token)) { it.string("user_id") }.also { update("DELETE FROM sessions WHERE id = ?", idOf(token)) }
        }
        userId?.let(ended)
    }

    /** Ends all of [userId]'s sign-ins, or all but [except]. */
    suspend fun revokeAll(userId: String, except: String? = null) {
        db.tx { update("DELETE FROM sessions WHERE user_id = ? AND id IS NOT ?", userId, except) }
        ended(userId)
    }

    /** Whether [sessionId] still counts: not ended, not too old, its person not turned off or removed. */
    suspend fun valid(sessionId: String): Boolean = db.tx {
        one("SELECT 1 FROM sessions s JOIN users u ON u.id = s.user_id WHERE s.id = ? AND s.expires_at > ? AND u.disabled = 0", sessionId, clock()) { true }
    } == true

    suspend fun purgeExpired() = db.tx { update("DELETE FROM sessions WHERE expires_at < ?", clock()) }

    companion object {
        /** The longest a browser signed in through single sign-on stays signed in, however often it's used. */
        const val SSO_WEB_MAX_MS = 30L * 24 * 3600 * 1000

        const val WEB_LIFETIME_MS = 30L * 24 * 3600 * 1000
        const val APP_LIFETIME_MS = 365L * 24 * 3600 * 1000
        private const val TOUCH_INTERVAL_MS = 5L * 60 * 1000

        fun lifetime(kind: SessionKind) = if (kind == SessionKind.WEB) WEB_LIFETIME_MS else APP_LIFETIME_MS

        fun idOf(token: String): String = sha256(token).hex()
    }
}
