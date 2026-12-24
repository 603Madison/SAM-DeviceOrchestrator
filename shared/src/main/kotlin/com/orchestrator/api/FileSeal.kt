package com.orchestrator.api

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypting a file for its way through the server: 256 KiB pieces, each AES-256-GCM with its number
 * and whether it's the last as the nonce, so pieces can't be reordered, dropped or cut off without it
 * showing. The key is made for one file and used for nothing else. The same in every client;
 * `docs/PROTOCOL.md` ("Files") has the words and a test vector.
 */
object FileSeal {
    const val PIECE = 256 * 1024
    const val TAG = 16
    const val KEY = 32

    class Damaged(message: String) : IOException(message)

    fun newKey(): ByteArray = ByteArray(KEY).also(SecureRandom()::nextBytes)

    /** How big a file of [size] bytes is once encrypted. */
    fun sealedSize(size: Long): Long = size + TAG * maxOf(1L, (size + PIECE - 1) / PIECE)

    /** Encrypts [input] to [output]; neither is closed. Returns how many bytes were read. */
    fun seal(key: ByteArray, input: InputStream, output: OutputStream): Long {
        require(key.size == KEY)
        var piece = ByteArray(PIECE)
        var ahead = ByteArray(PIECE)
        var length = input.fill(piece)
        var total = 0L
        var number = 0L
        while (true) {
            // Whether this is the last piece is part of what's sealed, so look one ahead.
            val next = if (length == PIECE) input.fill(ahead) else 0
            output.write(cipher(Cipher.ENCRYPT_MODE, key, number, last = next == 0).doFinal(piece, 0, length))
            total += length
            if (next == 0) return total
            number++
            piece = ahead.also { ahead = piece }
            length = next
        }
    }

    /**
     * Decrypts [input] to [output] ([Damaged] if anything's wrong with it, or it isn't [size] bytes).
     * What's written is only to be trusted once this returns: keep it somewhere temporary until then.
     */
    fun open(key: ByteArray, input: InputStream, output: OutputStream, size: Long, progress: (Long) -> Unit = {}) {
        if (key.size != KEY) throw Damaged("The file's key isn't one")
        var piece = ByteArray(PIECE + TAG)
        var ahead = ByteArray(PIECE + TAG)
        var length = input.fill(piece)
        var total = 0L
        var number = 0L
        while (true) {
            val next = if (length == piece.size) input.fill(ahead) else 0
            val plain = try {
                if (length < TAG) throw Damaged("The file ended early")
                cipher(Cipher.DECRYPT_MODE, key, number, last = next == 0).doFinal(piece, 0, length)
            } catch (e: AEADBadTagException) {
                throw Damaged("The file was damaged on the way")
            }
            total += plain.size
            if (total > size) throw Damaged("The file is bigger than it said")
            output.write(plain)
            progress(total)
            if (next == 0) break
            number++
            piece = ahead.also { ahead = piece }
            length = next
        }
        if (total != size) throw Damaged("The file ended early")
    }

    private fun cipher(mode: Int, key: ByteArray, number: Long, last: Boolean): Cipher {
        val nonce = ByteBuffer.allocate(12).put(ByteArray(3)).putLong(number).put(if (last) 1 else 0).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG * 8, nonce)) }
    }

    /** Reads until [buffer] is full or the stream ends. */
    private fun InputStream.fill(buffer: ByteArray): Int {
        var read = 0
        while (read < buffer.size) {
            val n = read(buffer, read, buffer.size - read)
            if (n < 0) break
            read += n
        }
        return read
    }
}
