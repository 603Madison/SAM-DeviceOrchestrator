package com.orchestrator.server.files

import com.orchestrator.server.ApiError
import com.orchestrator.server.Services
import com.orchestrator.server.auth.principal
import com.orchestrator.server.devices.device
import com.orchestrator.server.devices.DeviceStore
import io.ktor.http.ContentType
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

/** Sending a file (docs/PROTOCOL.md, "Files"): the bytes come encrypted, and go when everyone has them. */
fun Route.fileRoutes(services: Services) {
    route("/api/files") {
        get("/limits") {
            call.principal(services) ?: throw ApiError.unauthorized()
            call.respond(services.files.limits())
        }
        // From a device, or from the web page.
        post {
            val principal = call.principal(services) ?: throw ApiError.unauthorized()
            if (!services.fileLimit.allow(principal.user.id)) throw ApiError.tooMany("That's a lot of files at once. Try again in a minute.")
            val to = call.request.queryParameters["to"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            if (to.isEmpty() || to.size > DeviceStore.MAX_DEVICES) throw ApiError.badRequest("Say which devices it's for")
            val mine = services.devices.list(principal.user.id).map { it.id }.toSet()
            if (!mine.containsAll(to)) throw ApiError.notFound("No such device")
            val length = call.request.contentLength() ?: throw ApiError.badRequest("Say how big the file is (Content-Length)")
            val from = services.devices.bySession(principal.session.id)
            call.respond(services.files.store(principal.user.id, from?.id, to, length, call.receiveChannel()))
        }
        get("/{id}") {
            val (_, device) = call.device(services)
            val file = services.files.forReceiver(call.parameters["id"].orEmpty(), device.id) ?: throw ApiError.notFound("That file isn't here any more")
            call.respond(LocalFileContent(file, ContentType.Application.OctetStream))
        }
        delete("/{id}") {
            val (_, device) = call.device(services)
            if (!services.files.done(call.parameters["id"].orEmpty(), device.id)) throw ApiError.notFound("That file isn't here any more")
            call.respond(mapOf("ok" to true))
        }
    }
}
