package com.orchestrator.server

import com.nimbusds.jwt.SignedJWT
import com.orchestrator.api.ApiJson
import com.orchestrator.api.Payload
import com.orchestrator.api.Ticket
import com.orchestrator.server.auth.LoginThrottle
import com.orchestrator.server.auth.OidcClient
import com.orchestrator.server.auth.OidcIdentity
import com.orchestrator.server.auth.network
import com.orchestrator.server.util.WindowLimit
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Things a careful look found, each kept from coming back. */
class HardeningTest {
    @Test
    fun `made-up usernames don't pile up in memory`() = serverTest { services ->
        val long = "x".repeat(200_000)
        repeat(5) {
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/auth/login") { json("""{"username":"$long$it","password":"x"}""") }.status)
        }
        assertEquals(0, services.throttle.kept)

        var now = 0L
        val throttle = LoginThrottle(clock = { now })
        repeat(40_000) { throttle.failed("ip:$it", "user:$it") }
        assertTrue("${throttle.kept}", throttle.kept <= 30_100)
        now += 16L * 60 * 1000
        throttle.tidy()
        assertEquals(0, throttle.kept)
    }

    @Test
    fun `a real run of guesses is still counted when names are made up around it`() {
        val throttle = LoginThrottle(clock = { 0 })
        repeat(10) { throttle.failed("ip:a", "user:maddie") }
        repeat(40_000) { throttle.failed("ip:$it", "user:$it") }
        assertTrue(runCatching { throttle.check("ip:a", "user:maddie") }.isFailure)
    }

    @Test
    fun `one IPv6 network is one address`() {
        assertEquals(network("2001:db8:1:2:3:4:5:6"), network("2001:db8:1:2::1"))
        assertFalse(network("2001:db8:1:2::1") == network("2001:db8:1:3::1"))
        assertEquals("192.0.2.1", network("192.0.2.1"))
        assertEquals("192.0.2.1", network("::ffff:192.0.2.1"))
        // Never a name to look up, however it's dressed.
        assertEquals("evil.example.com", network("evil.example.com"))
        assertEquals("a:b:evil.example.com", network("a:b:evil.example.com"))
        assertEquals(64, network("y".repeat(5000)).length)
    }

    @Test
    fun `limits forget who hasn't been by`() {
        var now = 0L
        val limit = WindowLimit(2, 1000) { now }
        assertTrue(limit.allow("a") && limit.allow("a") && !limit.allow("a"))
        now = 1000
        assertTrue(limit.allow("a"))
    }

    private fun identity(name: String, vararg groups: String) =
        OidcIdentity("https://auth.example.com/", "sub-$name", name, name, null, groups.toSet())

    @Test
    fun `a ticket says who the identity provider said, not a name that was changed to fit`() = serverTest { services ->
        services.settings.update { it.copy(publicUrl = "https://o.example.com", apps = Services.appsFrom("music=https://music.example.com")) }
        // Maddie's look-alike got here first, and the name that was left.
        val user = services.users.create(services.users.freeUsername("maddie!"), password = "a-long-password-mine", oidcIssuer = "https://auth.example.com/", oidcSubject = "sub-maddie!")
        assertEquals("maddie", user.username)
        services.users.setIdentity(user.id, identity("maddie!", "family"))
        val ticket = ApiJson.decodeFromString(Ticket.serializer(), device("maddie", "Laptop").post("/api/tickets", """{"app":"music"}""").bodyAsText())
        assertEquals("maddie!", SignedJWT.parse(ticket.ticket).jwtClaimsSet.getStringClaim("preferred_username"))
    }

    @Test
    fun `after a month the identity provider is asked again before more tickets`() {
        var now = System.currentTimeMillis()
        val services = testServices(clock = { now })
        serverTest(services) {
            services.settings.update { it.copy(publicUrl = "https://o.example.com", apps = Services.appsFrom("music=https://music.example.com")) }
            val user = services.users.create("maddie", password = "a-long-password-mine", oidcIssuer = "https://auth.example.com/", oidcSubject = "sub-maddie")
            services.users.setIdentity(user.id, identity("maddie", "family-admins"))
            val laptop = device("maddie", "Laptop")
            now += 29L * 24 * 3600 * 1000
            assertEquals(HttpStatusCode.OK, laptop.post("/api/tickets", """{"app":"music"}""").status)
            now += 2L * 24 * 3600 * 1000
            val refused = laptop.post("/api/tickets", """{"app":"music"}""")
            assertEquals(HttpStatusCode.Forbidden, refused.status)
            assertTrue(refused.bodyAsText().contains("web page again"))
            assertEquals("the device itself stays signed in", HttpStatusCode.OK, laptop.get("/api/devices").status)
            services.users.setIdentity(user.id, identity("maddie"))
            assertEquals(HttpStatusCode.OK, laptop.post("/api/tickets", """{"app":"music"}""").status)
        }
    }

    @Test
    fun `tickets wait for the public address, and Admin is for the web page`() = serverTest { services ->
        newUser("maddie")
        services.settings.update { it.copy(apps = Services.appsFrom("music=https://music.example.com")) }
        assertEquals(HttpStatusCode.Conflict, device("maddie", "Laptop").post("/api/tickets", """{"app":"music"}""").status)
        val console = device("admin", "Console", password = "break-glass-pw")
        assertEquals(HttpStatusCode.Forbidden, console.get("/api/admin/settings").status)
    }

    @Test
    fun `a sign-in on its way ends with the others`() = serverTest { services ->
        newUser("maddie")
        val id = services.users.byUsername("maddie")!!.id
        val verifier = "v".repeat(43)
        val code = services.pending.issueAppCode(id, OidcClient.challengeOf(verifier))
        services.sessions.revokeAll(id)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/auth/app/token") { json("""{"code":"$code","verifier":"$verifier"}""") }.status)
    }

    @Test
    fun `a group with no name isn't one`() {
        assertEquals(emptySet<String>(), OidcClient.groupsOf(""))
        assertEquals(setOf("family"), OidcClient.groupsOf(listOf("", "family", " ")))
    }

    @Test
    fun `a new password is a new one`() = serverTest {
        newUser("maddie")
        val browser = browser()
        browser.post("/api/auth/login") { json("""{"username":"maddie","password":"a-long-password-mine"}""") }
        assertEquals(HttpStatusCode.BadRequest, browser.postJson("/api/me/password", """{"current":"a-long-password-mine","new":"a-long-password-mine"}""").status)
    }

    @Test
    fun `a device that's gone doesn't keep the others from getting theirs`() = serverTest { services ->
        newUser("maddie")
        val laptop = device("maddie", "Laptop")
        val phone = device("maddie", "Phone", "ANDROID")
        val tablet = device("maddie", "Tablet", "ANDROID")
        services.sessions.revoke(services.users.byUsername("maddie")!!.id, services.devices.sessionOf(services.users.byUsername("maddie")!!.id, tablet.device.id)!!)
        val sent = laptop.post("/api/messages", sendBody(Payload.Ring(), phone.device, tablet.device))
        assertEquals(sent.bodyAsText(), HttpStatusCode.OK, sent.status)
        assertTrue(sent.bodyAsText().contains(""""unknown":["${tablet.device.id}"]"""))
        assertEquals(1, phone.waiting().size)
    }
}
