package com.orchestrator.server

import com.orchestrator.api.ApiJson
import com.orchestrator.api.FileSeal
import com.orchestrator.api.Payload
import com.orchestrator.api.StoredFile
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.Base64

class FilesTest {
    private suspend fun TestDevice.upload(bytes: ByteArray, vararg to: String): HttpResponse =
        client.post("/api/files?to=${to.joinToString(",")}") { header("Authorization", "Bearer $token"); setBody(bytes) }

    private suspend fun TestDevice.remove(path: String): HttpResponse = client.delete(path) { header("Authorization", "Bearer $token") }
    private suspend fun stored(answer: HttpResponse): StoredFile {
        assertEquals(answer.bodyAsText(), HttpStatusCode.OK, answer.status)
        return ApiJson.decodeFromString(StoredFile.serializer(), answer.bodyAsText())
    }

    private fun onDisk(services: Services) = services.config.filesDir.listFiles().orEmpty().size

    @Test
    fun `a file goes from one device to another, and is forgotten once it's there`() = serverTest { services ->
        newUser("maddie")
        val laptop = device("maddie", "Laptop")
        val phone = device("maddie", "Phone", "ANDROID")
        val plain = ByteArray(700_000) { (it * 7).toByte() }
        val key = FileSeal.newKey()
        val sealed = ByteArrayOutputStream().also { FileSeal.seal(key, ByteArrayInputStream(plain), it) }.toByteArray()

        val file = stored(laptop.upload(sealed, phone.device.id))
        val note = Payload.File(file.id, Base64.getEncoder().encodeToString(key), "holiday.jpg", plain.size.toLong(), "image/jpeg")
        laptop.post("/api/messages", sendBody(note, phone.device))

        val got = phone.open(phone.waiting().single()) as Payload.File
        assertEquals("holiday.jpg", got.name)
        val bytes = phone.get("/api/files/${got.id}").bodyAsBytes()
        val opened = ByteArrayOutputStream().also { FileSeal.open(Base64.getDecoder().decode(got.key), ByteArrayInputStream(bytes), it, got.size) }
        assertArrayEquals(plain, opened.toByteArray())

        // Only a receiver may fetch it: not the sender, not a stranger, not the web page.
        assertEquals(HttpStatusCode.NotFound, laptop.get("/api/files/${file.id}").status)
        newUser("sam")
        val sam = device("sam", "Sam's laptop")
        assertEquals(HttpStatusCode.NotFound, sam.get("/api/files/${file.id}").status)
        assertEquals(HttpStatusCode.NotFound, sam.remove("/api/files/${file.id}").status)
        assertEquals(HttpStatusCode.NotFound, sam.upload(sealed, phone.device.id).status)

        assertEquals(1, onDisk(services))
        assertEquals(HttpStatusCode.OK, phone.remove("/api/files/${file.id}").status)
        assertEquals(0, onDisk(services))
        assertEquals(HttpStatusCode.NotFound, phone.get("/api/files/${file.id}").status)
    }

    @Test
    fun `a file for two devices stays until both have it, unless its sender takes it back`() = serverTest { services ->
        newUser("maddie")
        val laptop = device("maddie", "Laptop")
        val phone = device("maddie", "Phone", "ANDROID")
        val tablet = device("maddie", "Tablet", "ANDROID")
        val first = stored(laptop.upload(ByteArray(100), phone.device.id, tablet.device.id))
        phone.remove("/api/files/${first.id}")
        assertEquals(HttpStatusCode.NotFound, phone.get("/api/files/${first.id}").status)
        assertEquals(HttpStatusCode.OK, tablet.get("/api/files/${first.id}").status)
        assertEquals(HttpStatusCode.OK, laptop.remove("/api/files/${first.id}").status)
        assertEquals(HttpStatusCode.NotFound, tablet.get("/api/files/${first.id}").status)
        assertEquals(0, onDisk(services))
    }

    @Test
    fun `there's a limit to one file, and to how much waits`() = serverTest { services ->
        services.settings.update { it.copy(fileMaxMb = 1) }
        newUser("maddie")
        val laptop = device("maddie", "Laptop")
        val phone = device("maddie", "Phone", "ANDROID")
        assertEquals(HttpStatusCode.PayloadTooLarge, laptop.upload(ByteArray(1024 * 1024 + 1), phone.device.id).status)
        repeat(4) { stored(laptop.upload(ByteArray(1024 * 1024), phone.device.id)) }
        assertEquals(HttpStatusCode.PayloadTooLarge, laptop.upload(ByteArray(10), phone.device.id).status)
        assertEquals(HttpStatusCode.BadRequest, laptop.upload(ByteArray(10)).status)
        assertEquals(HttpStatusCode.BadRequest, laptop.upload(ByteArray(0), phone.device.id).status)
        assertEquals("nothing refused was kept", 4, onDisk(services))
    }

    @Test
    fun `old files and messages, and those for devices that are gone, are cleared out`() {
        var now = System.currentTimeMillis()
        val services = testServices(clock = { now })
        serverTest(services) {
            newUser("maddie")
            val laptop = device("maddie", "Laptop")
            val phone = device("maddie", "Phone", "ANDROID")
            val tablet = device("maddie", "Tablet", "ANDROID")
            stored(laptop.upload(ByteArray(10), phone.device.id))
            stored(laptop.upload(ByteArray(10), tablet.device.id))
            laptop.post("/api/messages", sendBody(Payload.Ring(), phone.device))
            laptop.remove("/api/devices/${tablet.device.id}")
            services.tidy()
            assertEquals("the removed tablet's went", 1, onDisk(services))
            now += 7L * 24 * 3_600_000 + 1
            services.tidy()
            assertEquals(0, onDisk(services))
            assertEquals(0L, services.db.tx { long("SELECT COUNT(*) FROM messages") })
            assertTrue(phone.waiting().isEmpty())
        }
    }
}
