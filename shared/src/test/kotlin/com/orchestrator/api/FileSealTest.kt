package com.orchestrator.api

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class FileSealTest {
    private val key = ByteArray(32) { it.toByte() }
    private fun seal(plain: ByteArray) = ByteArrayOutputStream().also { FileSeal.seal(key, ByteArrayInputStream(plain), it) }.toByteArray()
    private fun open(sealed: ByteArray, size: Int, with: ByteArray = key) =
        ByteArrayOutputStream().also { FileSeal.open(with, ByteArrayInputStream(sealed), it, size.toLong()) }.toByteArray()

    @Test
    fun `files of every awkward size survive the trip`() {
        for (size in listOf(0, 1, FileSeal.PIECE - 1, FileSeal.PIECE, FileSeal.PIECE + 1, FileSeal.PIECE * 3)) {
            val plain = ByteArray(size) { (it * 31).toByte() }
            val sealed = seal(plain)
            assertEquals(FileSeal.sealedSize(size.toLong()), sealed.size.toLong())
            assertArrayEquals(plain, open(sealed, size))
        }
    }

    @Test
    fun `a file that was cut, swapped about or changed doesn't open`() {
        val size = FileSeal.PIECE * 2 + 5
        val sealed = seal(ByteArray(size) { it.toByte() })
        val piece = FileSeal.PIECE + FileSeal.TAG
        fun refused(bytes: ByteArray, said: Int = size, with: ByteArray = key) =
            assertTrue(runCatching { open(bytes, said, with) }.exceptionOrNull() is FileSeal.Damaged)
        refused(sealed.copyOf(piece)) // the end dropped at a piece's edge
        refused(sealed.copyOf(sealed.size - 1))
        refused(sealed.copyOfRange(piece, piece * 2) + sealed.copyOfRange(0, piece) + sealed.copyOfRange(piece * 2, sealed.size))
        refused(sealed.clone().also { it[10] = (it[10] + 1).toByte() })
        refused(sealed + ByteArray(3))
        refused(sealed, said = size - 1)
        refused(sealed, said = size + 1)
        refused(sealed, with = ByteArray(32))
        refused(ByteArray(0), said = 0)
    }

    /** The vector in docs/PROTOCOL.md: every client must make the same bytes. */
    @Test
    fun `the published test vector`() {
        val sealed = seal(ByteArray(FileSeal.PIECE + 1) { 0x61 })
        assertEquals(262_177, sealed.size)
        assertEquals("39a44f11220ed89eba7fa6b72e53636befb87c4f0f8c4bde3e56b8739971976a", MessageDigest.getInstance("SHA-256").digest(sealed).joinToString("") { "%02x".format(it) })
    }
}
