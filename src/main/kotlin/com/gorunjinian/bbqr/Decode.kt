package com.gorunjinian.bbqr

import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

internal object Decode {

    /**
     * Decodes the data of [parts], in order. Hex and Base32 data can't exceed what the parts carry,
     * but Zlib data can inflate to about a thousand times its size, so inflating stops with
     * [DecodeError.DecompressedTooLarge] once the output passes [maxDecompressedSize] bytes.
     */
    fun decodeOrderedParts(
        parts: List<String>,
        encoding: Encoding,
        maxDecompressedSize: Int = DEFAULT_MAX_DECOMPRESSED_SIZE,
    ): ByteArray = when (encoding) {
        Encoding.Hex -> decodeHexParts(parts)
        Encoding.Base32 -> decodeBase32Parts(parts)
        Encoding.Zlib -> {
            val bytes = decodeBase32Parts(parts)
            zlibDecompress(bytes, maxDecompressedSize)
        }
    }

    private fun decodeHexParts(parts: List<String>): ByteArray {
        val output = ByteArrayOutputStream()
        for ((index, part) in parts.withIndex()) {
            try {
                output.write(hexDecode(part))
            } catch (e: Exception) {
                throw DecodeError.UnableToDecodeHex(index, e.message ?: "Unknown error")
            }
        }
        return output.toByteArray()
    }

    private fun decodeBase32Parts(parts: List<String>): ByteArray {
        val output = ByteArrayOutputStream()
        for ((index, part) in parts.withIndex()) {
            try {
                output.write(Base32.decode(part))
            } catch (e: Exception) {
                throw DecodeError.UnableToDecodeBase32(index, e.message ?: "Unknown error")
            }
        }
        return output.toByteArray()
    }

    private fun hexDecode(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Hex string must have even length" }
        return ByteArray(hex.length / 2) { i ->
            val high = Character.digit(hex[i * 2], 16)
            val low = Character.digit(hex[i * 2 + 1], 16)
            require(high >= 0 && low >= 0) { "Invalid hex character at position ${i * 2}" }
            ((high shl 4) or low).toByte()
        }
    }

    /**
     * Inflates [data], which BBQr sends as raw deflate, though some encoders wrap it in a zlib
     * header. Both readings are tried, raw first, and a reading that reaches the end of its stream
     * wins. Otherwise the bytes of a stream that stops short are taken, raw first. Data that
     * inflates past [maxSize] is refused at once: the other reading would only inflate it again.
     */
    private fun zlibDecompress(data: ByteArray, maxSize: Int): ByteArray {
        val raw = read(data, nowrap = true, maxSize)
        raw.getOrNull()?.takeIf { it.ended }?.let { return it.bytes }

        val wrapped = read(data, nowrap = false, maxSize)
        wrapped.getOrNull()?.takeIf { it.ended }?.let { return it.bytes }

        listOf(raw, wrapped).firstNotNullOfOrNull { reading ->
            reading.getOrNull()?.bytes?.takeIf { it.isNotEmpty() }
        }?.let { return it }

        val error = wrapped.exceptionOrNull() ?: throw DecodeError.UnableToInflateZlib("No data produced")
        throw error as? DecodeError ?: DecodeError.UnableToInflateZlib(error.message ?: "Unknown decompression error")
    }

    /** The bytes one reading of the data gave, and whether its deflate stream ended. */
    private class Inflated(val bytes: ByteArray, val ended: Boolean)

    /** One reading of [data]; a failure is returned rather than thrown, except for data past [maxSize]. */
    private fun read(data: ByteArray, nowrap: Boolean, maxSize: Int): Result<Inflated> = try {
        Result.success(inflate(data, nowrap, maxSize))
    } catch (e: DecodeError.DecompressedTooLarge) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /** Appends [count] bytes of [buffer] to [result], unless that takes it past [maxSize]. */
    private fun writeWithinLimit(result: ByteArrayOutputStream, buffer: ByteArray, count: Int, maxSize: Int) {
        if (count > maxSize - result.size()) throw DecodeError.DecompressedTooLarge(maxSize)
        result.write(buffer, 0, count)
    }

    private fun inflate(data: ByteArray, nowrap: Boolean, maxSize: Int): Inflated {
        val inflater = Inflater(nowrap)
        try {
            inflater.setInput(data)
            val result = ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count == 0) {
                    // A zlib header with FDICT set asks for a preset dictionary. BBQr has none, and
                    // inflate() keeps returning 0 without needing input, so this loop never ended.
                    if (inflater.needsDictionary()) {
                        throw DecodeError.UnableToInflateZlib("Stream requires a preset dictionary")
                    }
                    if (inflater.needsInput()) break
                }
                writeWithinLimit(result, buffer, count, maxSize)
            }
            return Inflated(result.toByteArray(), ended = inflater.finished())
        } finally {
            inflater.end()
        }
    }
}
