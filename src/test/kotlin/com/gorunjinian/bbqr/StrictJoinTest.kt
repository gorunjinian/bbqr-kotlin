package com.gorunjinian.bbqr

import java.util.zip.Deflater
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * A join that completes must have every part of one payload. Whatever the parts, both joiners either
 * return all of the data or say why not.
 */
class StrictJoinTest {

    private fun hexPart(count: String, index: String, data: String) = "B\$HP$count$index$data"

    private fun assertInProgress(partsLeft: Int, result: ContinuousJoinResult) =
        assertEquals(ContinuousJoinResult.InProgress(partsLeft), result)

    private fun assertJoins(expected: ByteArray, parts: List<String>) {
        assertContentEquals(expected, Joined.fromParts(parts).data)
        val joiner = ContinuousJoiner()
        val result = parts.map { joiner.addPart(it) }.last()
        assertContentEquals(expected, assertIs<ContinuousJoinResult.Complete>(result).joined.data)
    }

    // ========== Parts without data ==========

    /** Each of these used to count as received, and the join completed with only `AA BB`. */
    @Test
    fun `parts with no data do not complete a join`() {
        val joiner = ContinuousJoiner()
        assertInProgress(2, joiner.addPart(hexPart("03", "00", "AABB")))
        repeat(3) {
            assertEquals(1, assertFailsWith<JoinError.PartWithNoData> { joiner.addPart(hexPart("03", "01", "")) }.index)
            assertEquals(2, assertFailsWith<JoinError.PartWithNoData> { joiner.addPart(hexPart("03", "02", "")) }.index)
        }

        // The refused parts changed nothing
        assertInProgress(1, joiner.addPart(hexPart("03", "01", "CCDD")))
        assertInProgress(1, joiner.addPart(hexPart("03", "01", "CCDD")))
        val result = assertIs<ContinuousJoinResult.Complete>(joiner.addPart(hexPart("03", "02", "EE")))
        assertEquals("AABBCCDDEE", result.joined.data.joinToString("") { "%02X".format(it) })
    }

    @Test
    fun `a first part with no data does not start a join`() {
        for (count in listOf("01", "02")) {
            val joiner = ContinuousJoiner()
            assertFailsWith<JoinError.PartWithNoData> { joiner.addPart(hexPart(count, "00", "")) }
            assertEquals(ContinuousJoinResult.NotStarted, joiner.addPart(""))
        }
    }

    @Test
    fun `the batch joiner names a missing part`() {
        val error = assertFailsWith<JoinError.MissingPart> {
            Joined.fromParts(listOf(hexPart("03", "00", "AABB"), hexPart("03", "02", "EE")))
        }
        assertEquals(1, error.index)
    }

    @Test
    fun `blank strings among the parts are skipped`() {
        assertContentEquals(byteArrayOf(1), Joined.fromParts(listOf("  ", hexPart("01", "00", "01"), "   ", "")).data)
    }

    // ========== Parts of another payload ==========

    @Test
    fun `a part that does not fit the others in length is refused by both joiners`() {
        val refused = listOf(
            listOf(hexPart("02", "00", "AA"), hexPart("02", "01", "AABBCCDDEE")),  // the last longer than the rest
            listOf(hexPart("02", "01", "AABBCCDDEE"), hexPart("02", "00", "AA")),  // the same, last part first
            listOf(hexPart("03", "00", "AABB"), hexPart("03", "01", "CC")),        // two lengths
            listOf(hexPart("02", "00", "AAB")),                                    // half a byte
            listOf("B\$2P0200AAAAAAA"),                                            // 7 characters of Base32
        )
        for (parts in refused) {
            val joiner = ContinuousJoiner()
            parts.dropLast(1).forEach { joiner.addPart(it) }
            assertFailsWith<JoinError.PartWithWrongLength> { joiner.addPart(parts.last()) }
            assertFailsWith<JoinError.PartWithWrongLength> { Joined.fromParts(parts) }
        }
    }

    @Test
    fun `a join goes on after a part that does not fit`() {
        val joiner = ContinuousJoiner()
        assertInProgress(2, joiner.addPart(hexPart("03", "00", "0102")))
        assertFailsWith<JoinError.PartWithWrongLength> { joiner.addPart(hexPart("03", "01", "FF")) }
        assertFailsWith<JoinError.DuplicatePartWrongContent> { joiner.addPart(hexPart("03", "00", "FFFF")) }
        assertFailsWith<HeaderParseError.InvalidHeaderParts> { joiner.addPart(hexPart("04", "01", "FFFF")) }
        assertInProgress(1, joiner.addPart(hexPart("03", "01", "0304")))
        val result = assertIs<ContinuousJoinResult.Complete>(joiner.addPart(hexPart("03", "02", "05")))
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5), result.joined.data)
    }

    @Test
    fun `everything the splitter produces joins in any order`() {
        val random = Random(1)
        for (encoding in Encoding.entries) {
            for (size in listOf(1, 2, 9, 10, 11, 47, 500, 3_001, 9_999)) {
                // Half random, so that Zlib has something to compress but not everything
                val data = ByteArray(size) { if (it % 2 == 0) random.nextInt().toByte() else 0 }
                val options = SplitOptions(encoding = encoding, maxVersion = Version.fromNumber(random.nextInt(8, 41)))
                val parts = SplitResult.fromData(data, FileType.Psbt, options).parts
                assertJoins(data, parts)
                assertJoins(data, parts.reversed())
                assertJoins(data, parts.shuffled(random))
            }
        }
    }

    // ========== After a decode error ==========

    /** The count went to -1 after this, and every later part decoded the payload again. */
    @Test
    fun `a join that cannot be decoded stays failed`() {
        val joiner = ContinuousJoiner()
        joiner.addPart(hexPart("02", "00", "ZZ"))
        val error = assertFailsWith<DecodeError.UnableToDecodeHex> { joiner.addPart(hexPart("02", "01", "AA")) }
        assertSame(error, assertFailsWith<DecodeError.UnableToDecodeHex> { joiner.addPart(hexPart("02", "01", "AA")) })
        assertSame(error, assertFailsWith<DecodeError.UnableToDecodeHex> { joiner.addPart(hexPart("02", "00", "BB")) })
    }

    // ========== Zlib data that is not all there ==========

    private val text = (1..400).joinToString(" ") { "word$it ${it * 7919 % 1000}" }.toByteArray()

    private fun rawDeflate(data: ByteArray, wrapped: Boolean = false): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, !wrapped)
        deflater.setInput(data)
        deflater.finish()
        val buffer = ByteArray(data.size + 64)
        return buffer.copyOf(deflater.deflate(buffer)).also { deflater.end() }
    }

    private fun assertInflateFails(message: String, compressed: ByteArray) {
        val part = "B\$ZU0100" + Base32.encode(compressed)
        val batch = assertIs<DecodeError.UnableToInflateZlib>(
            assertFailsWith<JoinError.Decode> { Joined.fromParts(listOf(part)) }.error
        )
        val continuous = assertFailsWith<DecodeError.UnableToInflateZlib> { ContinuousJoiner().addPart(part) }
        assertEquals(message, batch.error)
        assertEquals(message, continuous.error)
    }

    /** Each cut came back as the start of the text, without an error. */
    @Test
    fun `a stream that was cut short is refused`() {
        for (compressed in listOf(rawDeflate(text), rawDeflate(text, wrapped = true), zlibCompress(text))) {
            for (percent in listOf(10, 30, 50, 80, 95, 99)) {
                assertInflateFails("Stream ends early", compressed.copyOf(compressed.size * percent / 100))
            }
            assertInflateFails("Stream ends early", compressed.copyOf(compressed.size - 1))
        }
    }

    @Test
    fun `bytes after the end of the stream are refused`() {
        assertInflateFails("10 bytes after the end of the stream", rawDeflate(text) + ByteArray(10))
        assertInflateFails("1 bytes after the end of the stream", rawDeflate(text, wrapped = true) + 0)
    }

    @Test
    fun `Base32 that ends inside a byte is refused`() {
        assertContentEquals(byteArrayOf(0), Base32.decode("AA"))
        for (text in listOf("A", "AAA", "AAAAAA", "AAAAAAAAA")) {
            assertFailsWith<IllegalArgumentException>(text) { Base32.decode(text) }
        }
    }

    // ========== Headers ==========

    @Test
    fun `the part count and index take only the digits of the format`() {
        // A sign, lowercase, fullwidth and Arabic-Indic digits: String.toInt(36) reads them all
        for (digits in listOf("-1", "+1", "ab", "\uFF10\uFF11", "\u0660\u0661", " 1", "$1")) {
            assertFailsWith<HeaderParseError.InvalidHeaderParts>(digits) { Header.parse("B\$HP${digits}00AA") }

            val badIndex = "B\$HP02${digits}AA"
            assertFailsWith<HeaderParseError.InvalidHeaderParts>(digits) { ContinuousJoiner().addPart(badIndex) }
            val error = assertFailsWith<JoinError.HeaderParse>(digits) { Joined.fromParts(listOf(badIndex)) }
            assertIs<HeaderParseError.InvalidHeaderParts>(error.error)
        }
        assertFailsWith<HeaderParseError.InvalidHeaderParts> { Header.parse("B\$HP0000AA") }
        assertFailsWith<JoinError.TooManyParts> { ContinuousJoiner().addPart("B\$HP0202AA") }
        assertEquals(1295, Header.parse("B\$HPZZ00AA").numParts)
    }

    // ========== Compressor ==========

    /** What was written after the buffer grew came back as zeros. */
    @Test
    fun `compressing data that grows gives the whole stream`() {
        for (size in listOf(2_000, 50_000, 300_000)) {
            val data = Random(size).nextBytes(size)
            val base32 = Base32.encode(zlibCompress(data))
            assertContentEquals(data, Decode.decodeOrderedParts(listOf(base32), Encoding.Zlib))
        }
    }
}
