package com.gorunjinian.bbqr

import com.jcraft.jzlib.Inflater
import com.jcraft.jzlib.JZlib
import java.io.ByteArrayOutputStream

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

    private fun zlibDecompress(data: ByteArray, maxSize: Int): ByteArray {
        // Try JZlib first (raw deflate, then zlib-wrapped), fall back to java.util.zip
        // if JZlib can't handle the stream (some deflate streams trigger JZlib edge cases).
        // Data that inflates past the limit is refused at once: another inflater would only
        // inflate it again.
        try {
            return inflateBytes(data, nowrap = true, maxSize)
        } catch (e: DecodeError.DecompressedTooLarge) {
            throw e
        } catch (_: Exception) {}
        try {
            return inflateBytes(data, nowrap = false, maxSize)
        } catch (e: DecodeError.DecompressedTooLarge) {
            throw e
        } catch (_: Exception) {}
        // Fallback: java.util.zip.Inflater handles all standard deflate streams
        try {
            return javaInflateBytes(data, nowrap = true, maxSize)
        } catch (e: DecodeError.DecompressedTooLarge) {
            throw e
        } catch (_: Exception) {}
        try {
            return javaInflateBytes(data, nowrap = false, maxSize)
        } catch (e: DecodeError) {
            throw e
        } catch (e: Exception) {
            throw DecodeError.UnableToInflateZlib(e.message ?: "Unknown decompression error")
        }
    }

    /** Appends [count] bytes of [buffer] to [result], unless that takes it past [maxSize]. */
    private fun writeWithinLimit(result: ByteArrayOutputStream, buffer: ByteArray, count: Int, maxSize: Int) {
        if (count > maxSize - result.size()) throw DecodeError.DecompressedTooLarge(maxSize)
        result.write(buffer, 0, count)
    }

    private fun javaInflateBytes(data: ByteArray, nowrap: Boolean, maxSize: Int): ByteArray {
        val inflater = java.util.zip.Inflater(nowrap)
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
            if (result.size() == 0) {
                throw DecodeError.UnableToInflateZlib("No data produced")
            }
            return result.toByteArray()
        } finally {
            inflater.end()
        }
    }

    private fun inflateBytes(data: ByteArray, nowrap: Boolean, maxSize: Int): ByteArray {
        val inflater = Inflater(15, nowrap)
        try {
            val output = ByteArray(data.size * 4)

            inflater.setInput(data, 0, data.size, false)
            inflater.setOutput(output, 0, output.size)

            val result = ByteArrayOutputStream()
            var status = inflater.inflate(JZlib.Z_NO_FLUSH)

            while (status != JZlib.Z_STREAM_END) {
                if (status != JZlib.Z_OK && status != JZlib.Z_BUF_ERROR) {
                    throw DecodeError.UnableToInflateZlib("Inflate failed with status: $status")
                }

                if (inflater.next_out_index > 0) {
                    writeWithinLimit(result, output, inflater.next_out_index, maxSize)
                    inflater.setOutput(output, 0, output.size)
                } else if (status == JZlib.Z_BUF_ERROR) {
                    throw DecodeError.UnableToInflateZlib("Inflate stalled: no progress possible")
                }

                status = inflater.inflate(JZlib.Z_NO_FLUSH)
            }

            if (inflater.next_out_index > 0) {
                writeWithinLimit(result, output, inflater.next_out_index, maxSize)
            }

            return result.toByteArray()
        } finally {
            inflater.end()
        }
    }
}
