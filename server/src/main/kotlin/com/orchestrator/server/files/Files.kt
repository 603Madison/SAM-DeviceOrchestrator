package com.orchestrator.server.files

import com.orchestrator.api.FileLimits
import com.orchestrator.api.StoredFile
import com.orchestrator.server.ApiError
import com.orchestrator.server.db.Database
import com.orchestrator.server.util.Random
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.io.File
import java.io.FileOutputStream

/**
 * Files on their way between a person's devices. What's kept is encrypted on the sending device with
 * a key that never comes here (it's in the sealed message to each receiver): the server knows a
 * file's size and who it's for, and keeps it until every receiver has it or it gets too old.
 */
class FileStore(
    private val db: Database,
    private val folder: File,
    /** The most one file may be, in bytes; a person may have [PER_PERSON] times that waiting. */
    private val maxBytes: suspend () -> Long,
    private val keepMs: suspend () -> Long,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = LoggerFactory.getLogger("samo.files")

    suspend fun limits() = FileLimits(maxBytes(), keepMs() / 1000)

    /**
     * Keeps [length] bytes of [body] for the devices [to] (the caller has checked they're
     * [userId]'s). The room is set aside before the bytes come, so many at once can't slip past.
     */
    suspend fun store(userId: String, fromDevice: String?, to: Set<String>, length: Long, body: ByteReadChannel): StoredFile {
        val most = maxBytes()
        if (length <= 0) throw ApiError.badRequest("There's nothing in that file")
        if (length > most) throw ApiError.tooBig("That file is too big for this server (${most / MB} MB at most)")
        folder.mkdirs()
        if (folder.usableSpace < length + SPARE) throw ApiError.tooBig("This server is out of room for files")
        val now = clock()
        val file = StoredFile(Random.id(), length, now + keepMs())
        db.tx {
            if (long("SELECT COALESCE(SUM(size), 0) FROM files WHERE user_id = ?", userId) + length > most * PER_PERSON) {
                throw ApiError.tooBig("You have a lot of files waiting already: let your devices collect them first")
            }
            update(
                "INSERT INTO files (id, user_id, from_device, size, created_at, expires_at, complete) VALUES (?, ?, ?, ?, ?, ?, 0)",
                file.id, userId, fromDevice, length, now, file.expiresAt,
            )
            to.forEach { update("INSERT INTO file_receivers (file_id, device_id) VALUES (?, ?)", file.id, it) }
        }
        try {
            withContext(Dispatchers.IO) {
                val part = path(file.id)
                val buffer = ByteArray(64 * 1024)
                var got = 0L
                FileOutputStream(part).use { out ->
                    while (true) {
                        // A sender that stalls doesn't hold its place for ever.
                        val n = withTimeoutOrNull(STALLED_MS) { body.readAvailable(buffer) } ?: throw ApiError.badRequest("The file stopped arriving")
                        if (n < 0) break
                        got += n
                        if (got > length) throw ApiError.badRequest("That's more than the file said it was")
                        out.write(buffer, 0, n)
                    }
                }
                if (got != length) throw ApiError.badRequest("The file ended early")
            }
            db.tx { update("UPDATE files SET complete = 1 WHERE id = ?", file.id) }
            return file
        } catch (e: Throwable) {
            withContext(NonCancellable) { forget(file.id) }
            throw e
        }
    }

    /** The file [id], for one of its receivers: null if it isn't there or isn't for [deviceId]. */
    suspend fun forReceiver(id: String, deviceId: String): File? = db.tx {
        one(
            "SELECT f.id FROM files f JOIN file_receivers r ON r.file_id = f.id WHERE f.id = ? AND r.device_id = ? AND f.complete = 1 AND f.expires_at > ?",
            id, deviceId, clock(),
        ) { it.string("id") }
    }?.let(::path)?.takeIf { it.isFile }

    /** [deviceId] has it (or doesn't want it); its sender takes it back from everyone. False if it's neither's. */
    suspend fun done(id: String, deviceId: String): Boolean {
        val (known, gone) = db.tx {
            val sender = one("SELECT 1 FROM files WHERE id = ? AND from_device = ?", id, deviceId) { true } == true
            val removed = update("DELETE FROM file_receivers WHERE file_id = ? AND device_id = ?", id, deviceId) > 0
            (sender || removed) to (sender || (removed && long("SELECT COUNT(*) FROM file_receivers WHERE file_id = ?", id) == 0L))
        }
        if (gone) forget(id)
        return known
    }

    private suspend fun forget(id: String) {
        db.tx { update("DELETE FROM files WHERE id = ?", id) }
        withContext(Dispatchers.IO) { path(id).delete() }
    }

    /**
     * Forgets files that are too old, that nobody is left to collect (a device was removed), or whose
     * sending never finished; and anything in the folder the database doesn't know (its person was removed).
     */
    suspend fun tidy() {
        val now = clock()
        val stale = db.tx {
            query(
                """SELECT id FROM files WHERE expires_at <= ? OR (complete = 0 AND created_at < ?)
                   OR NOT EXISTS (SELECT 1 FROM file_receivers r WHERE r.file_id = files.id)""",
                now, now - UNFINISHED_MS,
            ) { it.string("id") }
        }
        stale.forEach { forget(it) }
        withContext(Dispatchers.IO) { folder.listFiles().orEmpty().toList() }.forEach { file ->
            val known = db.tx { one("SELECT 1 FROM files WHERE id = ?", file.name) { true } } == true
            if (!known && now - file.lastModified() > UNFINISHED_MS) withContext(Dispatchers.IO) { file.delete() }
        }
        if (stale.isNotEmpty()) log.info("Forgot {} old files", stale.size)
    }

    // Ids are ours (letters, digits, - and _), never a name from outside.
    private fun path(id: String) = File(folder, id)

    companion object {
        const val MB = 1024L * 1024
        const val PER_PERSON = 4
        private const val SPARE = 256 * MB
        private const val STALLED_MS = 60_000L
        private const val UNFINISHED_MS = 6L * 3_600_000
    }
}
