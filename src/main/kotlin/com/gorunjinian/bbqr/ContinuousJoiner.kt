package com.gorunjinian.bbqr

sealed class ContinuousJoinResult {
    data object NotStarted : ContinuousJoinResult()
    data class InProgress(val partsLeft: Int) : ContinuousJoinResult()
    data class Complete(val joined: Joined) : ContinuousJoinResult()
}

/**
 * Joins BBQr parts as they are scanned, in any order.
 *
 * The first part decides the encoding, file type and number of parts. A part that doesn't fit the
 * ones before it is refused with an exception and otherwise ignored, so the join can go on. BBQr has
 * no payload id or checksum, though: parts of two payloads that agree in all of that, and in length,
 * can't be told apart.
 *
 * @param maxDecompressedSize the most bytes Zlib data may inflate to; past it, completing the join
 *   throws [DecodeError.DecompressedTooLarge].
 */
class ContinuousJoiner(private val maxDecompressedSize: Int = DEFAULT_MAX_DECOMPRESSED_SIZE) {
    init {
        require(maxDecompressedSize > 0) { "maxDecompressedSize must be positive, got $maxDecompressedSize" }
    }

    private sealed class State {
        data object Initial : State()
        class InProgress(val collector: PartCollector) : State()
        class Complete(val joined: Joined) : State()
        class Failed(val error: DecodeError) : State()
    }

    private var state: State = State.Initial

    /**
     * Adds a part. An empty string changes nothing and returns the current state.
     *
     * @throws HeaderParseError when [part] has no valid header, or not that of the first part
     * @throws JoinError when [part] doesn't fit the parts before it
     * @throws DecodeError when every part is in and the data can't be decoded. More parts can't change
     *   that, so every later call throws it again; scan again with a new joiner.
     */
    fun addPart(part: String): ContinuousJoinResult {
        val current = state
        if (part.isNotEmpty() && (current is State.Initial || current is State.InProgress)) {
            state = add(part, (current as? State.InProgress)?.collector)
        }
        return currentResult()
    }

    private fun currentResult(): ContinuousJoinResult = when (val s = state) {
        is State.Initial -> ContinuousJoinResult.NotStarted
        is State.InProgress -> ContinuousJoinResult.InProgress(s.collector.partsLeft)
        is State.Complete -> ContinuousJoinResult.Complete(s.joined)
        is State.Failed -> throw s.error
    }

    private fun add(part: String, started: PartCollector?): State {
        val header = Header.parse(part)
        if (started != null && header != started.header) {
            throw HeaderParseError.InvalidHeaderParts("Header parts do not match")
        }

        val collector = started ?: PartCollector(header)
        collector.add(part)
        if (collector.partsLeft > 0) return State.InProgress(collector)

        return try {
            val data = Decode.decodeOrderedParts(collector.orderedParts(), header.encoding, maxDecompressedSize)
            State.Complete(Joined(header.encoding, header.fileType, data))
        } catch (e: DecodeError) {
            State.Failed(e)
        }
    }
}
