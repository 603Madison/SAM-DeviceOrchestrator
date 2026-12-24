package com.orchestrator.server

import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jwt.SignedJWT
import com.orchestrator.api.ApiJson
import com.orchestrator.api.Ticket
import com.orchestrator.server.kit.OrchestratorTickets
import com.orchestrator.server.matrix.Matrix
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

class MatrixTest {
    private suspend fun Services.withMatrix() = settings.update {
        it.copy(publicUrl = "https://orchestrator.example.com", matrix = MatrixSettings("https://matrix.example.com", "example.com"), apps = Services.appsFrom("music=https://music.example.com"))
    }

    private suspend fun TestDevice.ticket(app: String): Ticket =
        ApiJson.decodeFromString(Ticket.serializer(), post("/api/tickets", """{"app":"$app"}""").bodyAsText())

    @Test
    fun `a device gets a sign-in the homeserver can check with the key in its settings`() = serverTest { services ->
        newUser("maddie")
        val laptop = device("maddie", "Laptop")
        services.settings.update { it.copy(publicUrl = "https://orchestrator.example.com") }
        assertEquals("none set up", HttpStatusCode.NotFound, laptop.post("/api/tickets", """{"app":"matrix"}""").status)
        services.withMatrix()
        val ticket = laptop.ticket("matrix")
        assertEquals("https://matrix.example.com", ticket.url)
        assertEquals("@maddie:example.com", ticket.userId)

        val config = services.matrix.config("https://orchestrator.example.com")!!
        val pem = config.substringAfter("-----BEGIN PUBLIC KEY-----").substringBefore("-----END").replace("\n", "")
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(pem))) as ECPublicKey
        val jwt = SignedJWT.parse(ticket.ticket)
        assertTrue(jwt.verify(ECDSAVerifier(key)))
        assertEquals("maddie", jwt.jwtClaimsSet.subject)
        assertEquals(listOf("matrix:example.com"), jwt.jwtClaimsSet.audience)
        assertTrue(config.contains("""audience = ["matrix:example.com"]"""))
        assertTrue(client.get("/api/orchestrator").bodyAsText().contains(""""serverName":"example.com""""))

        // It's no sign-in anywhere else in the family.
        val kit = OrchestratorTickets({ services.tickets.publicKeys() })
        try {
            kit.verify(ticket.ticket, "https://orchestrator.example.com", listOf("https://music.example.com", "matrix:example.com"), "matrix")
            fail()
        } catch (e: OrchestratorTickets.Refused) {
            assertTrue(e.message!!.contains("isn't a sign-in ticket"))
        }
        assertEquals("the break-glass admin has no Matrix account", HttpStatusCode.Forbidden, device("admin", "Console", password = "break-glass-pw").post("/api/tickets", """{"app":"matrix"}""").status)
    }

    @Test
    fun `a Matrix name is one person's for good`() = serverTest { services ->
        services.withMatrix()
        newUser("Maddie")
        val first = device("maddie", "Laptop").ticket("matrix").userId
        assertEquals("@maddie:example.com", first)
        services.users.delete(services.users.byUsername("maddie")!!.id)
        newUser("maddie")
        assertEquals("@maddie-2:example.com", device("maddie", "Laptop").ticket("matrix").userId)

        // Usernames that could collide, or that the homeserver keeps for itself, don't.
        assertNotEquals("conduit", services.matrix.localpart("u1", "conduit"))
        assertEquals("maddie=40example.com", services.matrix.localpart("u2", "maddie@example.com"))
        assertEquals("maddie-2-2", services.matrix.localpart("u3", "maddie-2"))
    }

    @Test
    fun `what goes in the homeserver's settings can't break out of them`() {
        listOf("https://x\"\n[global]", "javascript:alert(1)", "https://matrix.example.com/path", "matrix.example.com").forEach { url ->
            assertTrue(url, runCatching { Matrix.validated(MatrixSettings(url, "example.com")) }.exceptionOrNull() is ApiError)
        }
        listOf("exa mple.com", "example.com\"", "", "a\nb").forEach { name ->
            assertTrue(name, runCatching { Matrix.validated(MatrixSettings("https://m.example.com", name)) }.exceptionOrNull() is ApiError)
        }
        assertEquals("example.com", Matrix.validated(MatrixSettings("https://m.example.com/", " Example.com ")).serverName)
    }

    @Test
    fun `the homeserver's settings are written beside it, and again when they change`() {
        val folder = Files.createTempDirectory("samo-matrix").toFile()
        val config = ServerConfig(
            dataDir = Files.createTempDirectory("samo-test").toFile(), adminPassword = "break-glass-pw", matrixConfig = folder.resolve("tuwunel.toml"),
            overrides = mapOf("SAMO_PUBLIC_URL" to "https://o.example.com", "SAMO_MATRIX_URL" to "https://m.example.com", "SAMO_MATRIX_SERVER_NAME" to "example.com"),
        )
        serverTest(testServices(config)) { services ->
            val file = folder.resolve("tuwunel.toml")
            assertTrue(file.readText().contains("""issuer = ["https://o.example.com"]"""))
            assertTrue(file.readText().contains("allow_federation = false"))
            services.settings.update { it.copy(matrix = it.matrix.copy(federation = true)) }
            services.matrix.writeConfig("https://o.example.com")
            assertTrue(file.readText().contains("allow_federation = true"))
        }
    }
}
