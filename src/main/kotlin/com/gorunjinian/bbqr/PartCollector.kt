package com.gorunjinian.bbqr

/**
 * Collects the parts of one payload, in any order, for both [Joined.fromParts] and [ContinuousJoiner].
 *
 * BBQr parts name no payload, so two payloads with the same [header] can't be told apart by it. What
 * can be checked is that the parts fit together: every part but the last has the same length, which
 * decodes to whole bytes, and the last is no longer than that. A part that is refused changes nothing.
 */
internal class PartCollector(val header: Header) {
    /** The data of each part, null until it is received. */
    private val parts = arrayOfNulls<String>(header.numParts)

    /** The length of every part but the last, once one of them is in. */
    private var partLength: Int? = null

    var partsLeft: Int = header.numParts
        private set

    /**
     * Adds [part], whose header must be [header]. A part that is in already is fine.
     *
     * @throws HeaderParseError when the part's index is not a number
     * @throws JoinError when the part is not one of this payload's
     */
    fun add(part: String) {
        val index = getIndexFromPart(part, header)
        val data = part.substring(HEADER_LENGTH)
        if (data.isEmpty()) throw JoinError.PartWithNoData(index)

        val current = parts[index]
        if (current != null) {
            if (current != data) throw JoinError.DuplicatePartWrongContent(index)
            return
        }

        checkLength(index, data.length)
        parts[index] = data
        partsLeft--
    }

    private fun checkLength(index: Int, length: Int) {
        val expected = partLength
        if (index == parts.lastIndex) {
            if (expected != null && length > expected) throw JoinError.PartWithWrongLength(index, length)
            return
        }
        val last = parts.last()
        val fits = length % header.encoding.splitMod == 0 &&
                (expected == null || length == expected) &&
                (last == null || last.length <= length)
        if (!fits) throw JoinError.PartWithWrongLength(index, length)
        partLength = length
    }

    /** The data of every part, in order. */
    fun orderedParts(): List<String> = parts.mapIndexed { index, data -> data ?: throw JoinError.MissingPart(index) }
}
