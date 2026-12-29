package com.gorunjinian.bbqr

data class Header(
    val encoding: Encoding,
    val fileType: FileType,
    val numParts: Int,
) {
    override fun toString(): String {
        return "B$${encoding.code}${fileType.code}${intToBase36(numParts)}"
    }

    companion object {
        fun parse(str: String): Header {
            if (str.isEmpty()) throw HeaderParseError.Empty()
            if (str.length < HEADER_LENGTH) throw HeaderParseError.InvalidHeaderSize(str.length)
            if (str[0] != 'B' || str[1] != '$') throw HeaderParseError.InvalidFixedHeader()

            val encoding = Encoding.fromCode(str[2])
                ?: throw HeaderParseError.InvalidEncoding(str[2])

            val fileType = FileType.fromCode(str[3])
                ?: throw HeaderParseError.InvalidFileType(str[3])

            val numPartsStr = str.substring(4, 6)
            val numParts = base36ToInt(numPartsStr)
            if (numParts == null || numParts == 0) {
                throw HeaderParseError.InvalidHeaderParts("Invalid number of parts: $numPartsStr")
            }

            return Header(encoding, fileType, numParts)
        }
    }
}

internal fun intToBase36(num: Int): String =
    num.toString(36).uppercase().padStart(2, '0')

/** Reads two digits of `0-9A-Z`. String.toInt(36) also takes a sign, lowercase and the digits of other scripts. */
private fun base36ToInt(str: String): Int? =
    if (str.all { it in '0'..'9' || it in 'A'..'Z' }) str.toInt(36) else null

internal fun getIndexFromPart(part: String, header: Header): Int {
    val indexStr = part.substring(6, 8)
    val index = base36ToInt(indexStr)
        ?: throw HeaderParseError.InvalidHeaderParts("Invalid part index: $indexStr")
    if (index >= header.numParts) {
        throw JoinError.TooManyParts(header.numParts, index + 1)
    }
    return index
}
