package com.gorunjinian.bbqr

import com.jcraft.jzlib.Deflater
import com.jcraft.jzlib.JZlib
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.fail

/**
 * Zlib data is compressed with JZlib, which can keep to the 10-bit window BBQr asks for, and
 * inflated with java.util.zip alone. These pin what inflating accepts: deflate from any encoder,
 * raw or zlib-wrapped, and nothing that isn't valid deflate.
 */
class ZlibInflaterTest {

    /** Compress with JZlib Deflater(Z_BEST_COMPRESSION, wbits=10, nowrap=true), as Encode.kt does */
    private fun jzlibCompress(data: ByteArray): ByteArray {
        val deflater = Deflater(JZlib.Z_BEST_COMPRESSION, 10, true)
        val output = ByteArray(data.size + 64)
        deflater.setInput(data, 0, data.size, false)
        deflater.setOutput(output, 0, output.size)
        deflater.params(JZlib.Z_BEST_COMPRESSION, JZlib.Z_DEFAULT_STRATEGY)
        var status = deflater.deflate(JZlib.Z_FINISH)
        while (status != JZlib.Z_STREAM_END) {
            if (status != JZlib.Z_OK) error("Deflate failed: $status")
            val newOutput = ByteArray(output.size * 2)
            output.copyInto(newOutput)
            deflater.setOutput(newOutput, deflater.next_out_index, newOutput.size - deflater.next_out_index)
            status = deflater.deflate(JZlib.Z_FINISH)
        }
        val size = deflater.next_out_index
        deflater.end()
        return output.copyOf(size)
    }

    /**
     * Compress with java.util.zip.Deflater, whose window is always 32 KiB. With [finish] false the
     * stream is only flushed, so every byte is there but the final block never comes.
     */
    private fun javaCompress(data: ByteArray, nowrap: Boolean = true, finish: Boolean = true): ByteArray {
        val deflater = java.util.zip.Deflater(java.util.zip.Deflater.BEST_COMPRESSION, nowrap)
        deflater.setInput(data)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        if (finish) {
            deflater.finish()
            while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
        } else {
            do {
                val count = deflater.deflate(buffer, 0, buffer.size, java.util.zip.Deflater.SYNC_FLUSH)
                out.write(buffer, 0, count)
            } while (count == buffer.size)
        }
        deflater.end()
        return out.toByteArray()
    }

    private fun decode(compressed: ByteArray): ByteArray =
        Decode.decodeOrderedParts(listOf(Base32.encode(compressed)), Encoding.Zlib)

    private val text = "Hello, BBQr world! This is a PSBT test payload.".toByteArray()

    // Repeats every 1,500 bytes, so an encoder with a full window reaches back past 1 KiB
    private val large = ByteArray(6_000) { ((it % 1_500) * 31 % 251).toByte() }

    @Test
    fun `inflates what the encoder produces`() {
        assertContentEquals(text, decode(jzlibCompress(text)))
        assertContentEquals(large, decode(jzlibCompress(large)))
    }

    @Test
    fun `inflates deflate made with a full window`() {
        assertContentEquals(text, decode(javaCompress(text)))
        assertContentEquals(large, decode(javaCompress(large)))
    }

    @Test
    fun `inflates zlib-wrapped data`() {
        // A zlib header and checksum around the deflate, as a non-spec encoder might send
        assertContentEquals(text, decode(javaCompress(text, nowrap = false)))
        assertContentEquals(large, decode(javaCompress(large, nowrap = false)))
    }

    @Test
    fun `a stream that is flushed but never finished still inflates`() {
        assertContentEquals(large, decode(javaCompress(large, finish = false)))
        assertContentEquals(large, decode(javaCompress(large, nowrap = false, finish = false)))
    }

    @Test
    fun `an empty stream inflates to nothing`() {
        // A final fixed-Huffman block holding only its end-of-block code
        assertContentEquals(ByteArray(0), decode(byteArrayOf(0x03, 0x00)))
    }

    @Test
    fun `a back-reference to before the start of the data is refused`() {
        // A final fixed-Huffman block whose first symbol copies 3 bytes from distance 1, when
        // nothing has been written yet. The JZlib inflater used before took streams like this.
        assertFailsWith<DecodeError.UnableToInflateZlib> { decode(byteArrayOf(0x03, 0x02, 0x00)) }
    }

    @Test
    fun `zlib-wrapped data with a wrong checksum is refused`() {
        val wrapped = javaCompress(text, nowrap = false)
        wrapped[wrapped.lastIndex] = (wrapped.last().toInt() xor 1).toByte()

        val error = assertFailsWith<DecodeError.UnableToInflateZlib> { decode(wrapped) }
        assertEquals("Unable to decompress zlib data: incorrect data check", error.message)
    }

    @Test
    fun `full bbqr split and rejoin with zlib`() {
        val original = ByteArray(500) { (it % 10).toByte() }
        val split = SplitResult.fromData(original, FileType.Psbt, SplitOptions(encoding = Encoding.Zlib))
        val joiner = ContinuousJoiner()
        for (part in split.parts) {
            val result = joiner.addPart(part)
            if (result is ContinuousJoinResult.Complete) {
                assertContentEquals(original, result.joined.data)
                return
            }
        }
        fail("ContinuousJoiner did not complete")
    }
}
