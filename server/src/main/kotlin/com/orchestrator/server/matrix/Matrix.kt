package com.orchestrator.server.matrix

import com.orchestrator.api.MatrixLink
import com.orchestrator.api.Ticket
import com.orchestrator.server.ApiError
import com.orchestrator.server.db.Database
import com.orchestrator.server.MatrixSettings
import com.orchestrator.server.SettingsStore
import com.orchestrator.server.tickets.Tickets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The Matrix homeserver beside the orchestrator (Tuwunel): messages and calls for the family's apps,
 * with nobody making a Matrix account by hand. The homeserver trusts sign-ins this server signs
 * (`org.matrix.login.jwt`), checked with the same public key as everyone else's tickets, and makes the
 * account the first time someone arrives with one.
 */
class Matrix(
    private val db: Database,
    private val settings: SettingsStore,
    private val tickets: Tickets,
    /** Where the homeserver reads its settings from, when it runs beside this one (`SAMO_MATRIX_CONFIG`). */
    private val configFile: File?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = LoggerFactory.getLogger("samo.matrix")

    suspend fun link(): MatrixLink? = settings.get().matrix.takeIf { it.ready }?.let { MatrixLink(it.url, it.serverName) }

    /**
     * [userId]'s name on the homeserver. Made from their username the first time, and theirs for good:
     * the row outlives the account, so nobody who takes the username later gets their messages.
     */
    suspend fun localpart(userId: String, username: String): String = db.tx {
        one("SELECT localpart FROM matrix_names WHERE user_id = ?", userId) { it.string("localpart") } ?: run {
            val base = localpartFor(username)
            val free = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }
                .first { it !in RESERVED && one("SELECT 1 FROM matrix_names WHERE localpart = ?", it) { true } == null }
            update("INSERT INTO matrix_names (user_id, localpart, created_at) VALUES (?, ?, ?)", userId, free, clock())
            free
        }
    }

    /** A sign-in to the homeserver for [userId], in the shape of any other app's ticket. */
    suspend fun ticket(issuer: String, userId: String, username: String): Ticket {
        val link = link() ?: throw ApiError.notFound("There's no Matrix server set up here")
        val localpart = localpart(userId, username)
        val (jwt, expires) = tickets.matrix(issuer, audience(link.serverName), localpart)
        return Ticket("matrix", link.url, jwt, expires, userId = "@$localpart:${link.serverName}")
    }

    /** The homeserver's settings for signing in through here: the whole file for one that runs beside it. */
    suspend fun config(issuer: String): String? {
        val link = link() ?: return null
        val host = link.url.substringAfter("://").trimEnd('/')
        val server = if (':' in host) host else "$host:443"
        return """
            |# Written by SuperAwesomeMagicalOrchestrator from its Matrix settings; it writes it again when they
            |# change, so change them there. Anything else goes in a second file (see docs/MATRIX.md).
            |
            |[global]
            |server_name = "${link.serverName}"
            |database_path = "/var/lib/tuwunel"
            |address = ["0.0.0.0"]
            |port = 8008
            |allow_registration = false
            |allow_federation = ${settings.get().matrix.federation}
            |grant_admin_to_first_user = false
            |
            |[global.well_known]
            |client = "${link.url}"
            |server = "$server"
            |
            |# People arrive signed in, with a note this orchestrator signed for this homeserver only.
            |[global.jwt]
            |enable = true
            |format = "ECDSA"
            |algorithm = "ES256"
            |key = ""${'"'}
            |${tickets.publicKeyPem().trim()}
            |""${'"'}
            |register_user = true
            |audience = ["${audience(link.serverName)}"]
            |issuer = ["$issuer"]
            |require_exp = true
            |require_nbf = true
            |validate_exp = true
            |validate_nbf = true
            |
        """.trimMargin()
    }

    /** Writes [config] where the homeserver reads it, if it runs beside this one and it changed. */
    suspend fun writeConfig(issuer: String) {
        val file = configFile ?: return
        val text = config(issuer) ?: return
        try {
            withContext(Dispatchers.IO) {
                if (file.isFile && file.readText() == text) return@withContext
                file.absoluteFile.parentFile.mkdirs()
                val next = File(file.absoluteFile.parentFile, ".${file.name}.new")
                next.writeText(text)
                Files.move(next.toPath(), file.absoluteFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                log.info("Wrote the Matrix homeserver's settings to {}; restart it to use them", file)
            }
        } catch (e: IOException) {
            // Everything else works without it.
            log.error("Couldn't write the Matrix homeserver's settings to {}: {}", file, e.message)
        }
    }

    companion object {
        fun audience(serverName: String) = "matrix:$serverName"

        /** Names homeservers keep for themselves. */
        private val RESERVED = setOf("conduit", "tuwunel", "server", "abuse", "admin", "root", "support")

        /**
         * A username as a Matrix localpart. Usernames are unique whatever their case, and may have an @,
         * which a localpart can't: it's written =40, as Matrix's own rules for mapping names say.
         */
        fun localpartFor(username: String): String = username.lowercase().replace("@", "=40")

        fun validated(settings: MatrixSettings): MatrixSettings {
            val url = settings.url.trim().trimEnd('/')
            val name = settings.serverName.trim().lowercase()
            if (url.isEmpty() && name.isEmpty()) return settings.copy(url = "", serverName = "")
            if (!URL.matches(url)) throw ApiError.badRequest("The Matrix server's address looks like https://matrix.example.com")
            if (!NAME.matches(name)) throw ApiError.badRequest("The Matrix server's name looks like example.com or matrix.example.com")
            return settings.copy(url = url, serverName = name)
        }

        // Both go into the homeserver's settings file: nothing that could end a string there.
        private val URL = Regex("https?://[A-Za-z0-9.-]{1,253}(:[0-9]{1,5})?")
        private val NAME = Regex("[a-z0-9.-]{1,230}(:[0-9]{1,5})?")
    }
}
