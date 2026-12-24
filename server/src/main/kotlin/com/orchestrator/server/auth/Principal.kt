package com.orchestrator.server.auth

import com.orchestrator.server.ApiError
import com.orchestrator.server.ServerConfig
import com.orchestrator.server.Services
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.host
import io.ktor.util.AttributeKey
import com.orchestrator.api.SessionInfo
import com.orchestrator.api.SessionKind
import com.orchestrator.api.User
import java.util.concurrent.ConcurrentHashMap
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The signed-in person making a request, and the sign-in they used. */
data class Principal(val user: User, val session: SessionInfo, val viaCookie: Boolean)

private class Resolved(val principal: Principal?)

private val PrincipalKey = AttributeKey<Resolved>("samo.principal")

const val SESSION_COOKIE = "samo_session"

/** The header the web app sends with every change, which other sites' pages can't send. */
const val CSRF_HEADER = "X-SAMO"

/**
 * Who's asking: from the session cookie (the web app) or an `Authorization: Bearer` token (the
 * phone app). Changes made with a cookie must carry [CSRF_HEADER], which a page on another site
 * can't add, so another site can't act for a signed-in person.
 */
suspend fun ApplicationCall.principal(services: Services, allowUpload: Boolean = false): Principal? {
    attributes.getOrNull(PrincipalKey)?.let { resolved ->
        return resolved.principal?.takeIf { it.session.kind.opensApi(allowUpload) }?.let { passwordChosen(it) }
    }
    val bearer = request.header(HttpHeaders.Authorization)?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
    val cookie = request.cookies[SESSION_COOKIE]
    val token = bearer ?: cookie
    val found = token?.let { services.sessions.resolve(it) }
        // App tokens never come as a cookie.
        ?.takeIf { bearer != null || it.second.kind == SessionKind.WEB }
        ?.let { (user, session) -> Principal(user, session, viaCookie = bearer == null) }
    if (found != null && found.viaCookie && request.local.method !in SAFE_METHODS && request.header(CSRF_HEADER) == null) {
        throw ApiError.forbidden("Missing $CSRF_HEADER header")
    }
    attributes.put(PrincipalKey, Resolved(found))
    return found?.takeIf { it.session.kind.opensApi(allowUpload) }?.let { passwordChosen(it) }
}

/**
 * An admin set this person's password (a new account, or a reset): until they choose their own,
 * nothing opens but what choosing one needs (who they are, the sign-in setup, signing out).
 */
private fun ApplicationCall.passwordChosen(principal: Principal): Principal {
    if (!principal.user.mustChangePassword) return principal
    val path = request.local.uri.substringBefore('?')
    val open = path.startsWith("/api/auth/") || path == "/api/me/password" || (path == "/api/me" && request.local.method == HttpMethod.Get)
    if (!open) throw ApiError.forbidden(CHOOSE_PASSWORD)
    return principal
}

/** Said to every other request while an admin-set password hasn't been changed yet. */
const val CHOOSE_PASSWORD = "Choose a new password first"

@Suppress("UNUSED_PARAMETER")
private fun SessionKind.opensApi(allowUpload: Boolean) = this == SessionKind.WEB || this == SessionKind.APP

/** The signed-in person. */
suspend fun ApplicationCall.requireUser(services: Services): User = (principal(services) ?: throw ApiError.unauthorized()).user

/** The signed-in admin. */
suspend fun ApplicationCall.requireAdmin(services: Services): User {
    val principal = principal(services) ?: throw ApiError.unauthorized()
    // From the web page only: a device stays signed in for a year, long after someone may have stopped being an admin.
    if (principal.session.kind != SessionKind.WEB) throw ApiError.forbidden("Admin is on the web page")
    return principal.user.also { if (!it.isAdmin) throw ApiError.forbidden() }
}

private val SAFE_METHODS = setOf(HttpMethod.Get, HttpMethod.Head, HttpMethod.Options)

/** Whether the person reached the server over HTTPS (directly, or through a trusted proxy). */
val ApplicationCall.isHttps: Boolean get() = request.origin.scheme == "https"

/**
 * Whether the browser is on HTTPS: directly or through a trusted proxy, or at the server's public
 * address when that's https (a TLS proxy the server wasn't told to trust). A plain-http address on
 * the home network still works, so its cookie can't be Secure.
 */
suspend fun ApplicationCall.onHttps(services: Services): Boolean {
    if (isHttps) return true
    val public = services.settings.get().publicUrl.toHttpUrlOrNull() ?: return false
    return public.scheme == "https" && public.host.equals(request.host(), ignoreCase = true)
}

fun ApplicationCall.sessionCookie(token: String, maxAgeSeconds: Long, secure: Boolean = isHttps) = Cookie(
    name = SESSION_COOKIE,
    value = token,
    encoding = CookieEncoding.RAW,
    maxAge = maxAgeSeconds.toInt(),
    path = "/",
    secure = secure,
    httpOnly = true,
    extensions = mapOf("SameSite" to "Strict"),
)

fun ApplicationCall.clearedSessionCookie(secure: Boolean = isHttps) = Cookie(
    name = SESSION_COOKIE,
    value = "",
    encoding = CookieEncoding.RAW,
    maxAge = 0,
    path = "/",
    secure = secure,
    httpOnly = true,
    extensions = mapOf("SameSite" to "Strict"),
)

/**
 * Where a request came from, for slowing down password guessing. Behind a reverse proxy, the
 * address the proxy saw: the header it sets ([ServerConfig.clientIpHeader], like Cloudflare's
 * CF-Connecting-IP), else the X-Forwarded-For entry added by the first of [ServerConfig.proxies]
 * proxies, counted from the end. Never simply the first entry: whoever sends the request can
 * write that one, and so get round the limit or use up someone else's.
 */
fun clientAddress(direct: String, headers: Headers, config: ServerConfig): String {
    if (!config.trustProxy) return network(direct)
    config.clientIpHeader?.let { name -> headers[name]?.trim()?.takeIf { it.isNotEmpty() }?.let { return network(it) } }
    val chain = headers.getAll("X-Forwarded-For").orEmpty().flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
    return network(chain.getOrNull((chain.size - config.proxies).coerceAtLeast(0)) ?: direct)
}

/**
 * An address as what's counted for limits: an IPv6 one as its /64, since whoever has one address
 * there has all of them. Anything that isn't an address is cut short and taken as it is.
 */
internal fun network(address: String): String {
    val plain = address.trim().removePrefix("[").substringBefore(']').substringBefore('%')
    if (plain.count { it == ':' } < 2 || !plain.all { it.isDigit() || it in "abcdefABCDEF:." }) return address.take(64)
    val bytes = runCatching { java.net.InetAddress.getByName(plain).address }.getOrNull() ?: return address.take(64)
    if (bytes.size != 16) return java.net.InetAddress.getByAddress(bytes).hostAddress // ::ffff:192.0.2.1 is an IPv4 one
    return java.net.InetAddress.getByAddress(bytes.copyOf(8) + ByteArray(8)).hostAddress + "/64"
}

/**
 * Slows down password guessing, without letting anyone lock someone else out: after
 * [maxFailures] wrong passwords for an account from one address, [maxFailuresPerAddress] from one
 * address (a reverse proxy can make everyone one address), or [maxFailuresPerAccount] for an
 * account from everywhere (guessing spread across many addresses), within [windowMs], more
 * attempts are refused until the window passes. A stranger failing on purpose only blocks
 * themselves, short of the account-wide limit.
 */
class LoginThrottle(
    private val maxFailures: Int = 10,
    private val maxFailuresPerAddress: Int = 50,
    private val maxFailuresPerAccount: Int = 200,
    private val windowMs: Long = 15L * 60 * 1000,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val failures = ConcurrentHashMap<String, List<Long>>()

    private fun keys(address: String, account: String) = listOf(address to maxFailuresPerAddress, "pair:$address|$account" to maxFailures, account to maxFailuresPerAccount)

    /**
     * Before a password is checked: refused past the limits, otherwise counted at once as if it were
     * wrong ([succeeded] takes it back). Counting it before the slow check, under one lock, means
     * many tries sent at the same moment can't all slip in before any of them is counted.
     */
    @Synchronized
    fun check(address: String, account: String): Long {
        val now = clock()
        if (keys(address, account).any { (key, max) -> recent(key, now) >= max }) {
            throw ApiError.tooMany("Too many wrong passwords. Try again in a few minutes.")
        }
        add(address, account, now)
        return now
    }

    /** A wrong password counted on its own (one not started with [check]). */
    @Synchronized
    fun failed(address: String, account: String) = add(address, account, clock())

    /** The right password: the try [check] counted ([at]) is taken back, and this address's count for the account starts again. */
    @Synchronized
    fun succeeded(address: String, account: String, at: Long? = null) {
        if (at != null) keys(address, account).forEach { (key, _) -> failures.computeIfPresent(key) { _, list -> (list - at).ifEmpty { null } } }
        failures.remove("pair:$address|$account")
    }

    private fun add(address: String, account: String, now: Long) {
        keys(address, account).forEach { (key, _) -> failures.compute(key) { _, list -> list.orEmpty().filter { now - it <= windowMs } + now } }
        if (failures.size > MAX_KEPT) {
            tidy()
            // Still too many: someone is making names up. The quietest go first, so a real run of guesses stays counted.
            val over = failures.size - MAX_KEPT
            if (over > 0) failures.entries.sortedBy { it.value.size }.take(over + MAX_KEPT / 10).forEach { failures.remove(it.key) }
        }
    }

    /** Forgets what's past its window. */
    @Synchronized
    fun tidy() {
        val now = clock()
        failures.entries.removeIf { (_, list) -> list.none { now - it <= windowMs } }
    }

    internal val kept: Int get() = failures.size

    private fun recent(key: String, now: Long): Int = failures[key]?.count { now - it <= windowMs } ?: 0

    private companion object {
        const val MAX_KEPT = 30_000
    }
}
