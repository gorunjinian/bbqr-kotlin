package com.gorunjinian.bbqr

import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.fail

/**
 * Zlib data comes from whoever shows the QR codes, and deflate inflates up to about a thousand
 * times, so joining must stop at a size limit and must end on any input.
 */
class DecompressionLimitTest {

    /** Raw deflate of [size] zero bytes, compressed in chunks so the input never sits in memory whole. */
    private fun deflatedZeros(size: Int): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(1 shl 20)
        val buffer = ByteArray(1 shl 16)
        var left = size
        while (left > 0) {
            val n = minOf(left, chunk.size)
            deflater.setInput(chunk, 0, n)
            left -= n
            while (!deflater.needsInput()) {
                out.write(buffer, 0, deflater.deflate(buffer))
            }
        }
        deflater.finish()
        while (!deflater.finished()) {
            out.write(buffer, 0, deflater.deflate(buffer))
        }
        deflater.end()
        return out.toByteArray()
    }

    /** Runs [block] on a daemon thread, failing if it hasn't finished within [millis]. */
    private fun <T> withinTime(millis: Long, block: () -> T): T {
        var result: Result<T>? = null
        val thread = Thread { result = runCatching(block) }.apply { isDaemon = true; start() }
        thread.join(millis)
        if (thread.isAlive) fail("Still running after $millis ms")
        return result!!.getOrThrow()
    }

    /**
     * A 6-byte zlib header with FDICT set (78 BB, then a dictionary id). Read as raw deflate it is a
     * stored block whose lengths disagree, so both JZlib attempts and java.util.zip's raw attempt
     * fail, and java.util.zip's zlib attempt then asks for a dictionary forever: its inflate()
     * returned 0 without needing input, which the loop didn't handle. One QR code froze the scanner.
     */
    @Test
    fun streamAskingForAPresetDictionaryIsRefusedInsteadOfLoopingForever() {
        val part = "B\$ZU0100" + Base32.encode(byteArrayOf(0x78, 0xBB.toByte(), 0, 0, 0, 0, 1, 2, 3, 4))
        assertEquals("B\$ZU0100PC5QAAAAAAAQEAYE", part)

        val error = withinTime(5_000) { assertFailsWith<DecodeError.UnableToInflateZlib> { ContinuousJoiner().addPart(part) } }
        assertEquals("Unable to decompress zlib data: Stream requires a preset dictionary", error.message)
    }

    @Test
    fun aDeflateBombStopsAtTheDefaultLimit() {
        // About 63 KB of deflate that inflates to 64 MiB: it used to be inflated in full
        val bomb = Base32.encode(deflatedZeros(64 shl 20))

        val error = assertFailsWith<DecodeError.DecompressedTooLarge> {
            Decode.decodeOrderedParts(listOf(bomb), Encoding.Zlib)
        }
        assertEquals(DEFAULT_MAX_DECOMPRESSED_SIZE, error.limit)
    }

    @Test
    fun theCallersLimitAppliesToBothJoiners() {
        val data = "The quick brown fox jumps over the lazy dog. ".repeat(2_000).toByteArray()  // 90,000 bytes
        val parts = SplitResult.fromData(data, FileType.UnicodeText, SplitOptions(encoding = Encoding.Zlib)).parts

        // Exactly at the limit still joins; one byte under refuses
        assertContentEquals(data, Joined.fromParts(parts, maxDecompressedSize = data.size).data)
        val wrapped = assertFailsWith<JoinError.Decode> { Joined.fromParts(parts, maxDecompressedSize = data.size - 1) }
        assertIs<DecodeError.DecompressedTooLarge>(wrapped.error)

        assertFailsWith<DecodeError.DecompressedTooLarge> {
            val joiner = ContinuousJoiner(maxDecompressedSize = data.size - 1)
            parts.forEach { joiner.addPart(it) }
        }
        val joiner = ContinuousJoiner(maxDecompressedSize = data.size)
        val result = parts.map { joiner.addPart(it) }.last()
        assertContentEquals(data, assertIs<ContinuousJoinResult.Complete>(result).joined.data)
    }

    @Test
    fun theDefaultsStillJoinOrdinaryData() {
        val data = "Hello, World!, but much larger and repeated! ".repeat(100).toByteArray()
        val parts = SplitResult.fromData(data, FileType.UnicodeText).parts

        assertContentEquals(data, Joined.fromParts(parts).data)
        val joiner = ContinuousJoiner()
        val result = parts.map { joiner.addPart(it) }.last()
        assertContentEquals(data, assertIs<ContinuousJoinResult.Complete>(result).joined.data)
    }

    @Test
    fun aLimitThatIsNotPositiveIsRejected() {
        assertFailsWith<IllegalArgumentException> { ContinuousJoiner(maxDecompressedSize = 0) }
        assertFailsWith<IllegalArgumentException> { Joined.fromParts(listOf("B\$HU0100AA"), maxDecompressedSize = -1) }
    }
}
