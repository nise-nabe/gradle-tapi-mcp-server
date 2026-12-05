package com.example.gradle.mcp.dependency

import java.nio.ByteBuffer

/** One hit inside a name's posting list (sorted by docId, line, column). */
internal data class OccPos(
    val docId: Int,
    val line: Int,
    val column: Int,
)

/** Incremental encoder for one occurrence posting list. */
internal class OccurrencePostingEncoder {
    private val writer = BitWriter(initialCapacity = 32)
    private var prevDoc = 0
    private var prevLine = -1
    private var prevColumn = -1

    var count: Int = 0
        private set

    fun add(docId: Int, line: Int, column: Int) {
        require(docId >= 0 && line >= 0 && column >= 0) {
            "occurrence fields must be non-negative"
        }
        val first = count == 0
        val docChange = first || docId != prevDoc
        if (docChange) {
            require(first || docId > prevDoc) {
                "occurrences must be sorted by ascending docId"
            }
            writer.writeBit(false) // doc change
            val gap =
                if (first) {
                    docId.toLong() + 1L
                } else {
                    (docId - prevDoc).toLong()
                }
            writer.writeDelta(gap)
            prevDoc = docId
        } else {
            writer.writeBit(true) // same doc
            require(
                line > prevLine || (line == prevLine && column >= prevColumn),
            ) {
                "occurrences within a document must be sorted by line, then column"
            }
        }
        if (docChange) {
            writer.writeDelta(line.toLong() + 1L)
            writer.writeDelta(column.toLong() + 1L)
        } else {
            val lineGap = line - prevLine
            writer.writeDelta(lineGap.toLong() + 1L)
            if (lineGap == 0) {
                writer.writeDelta((column - prevColumn).toLong() + 1L)
            } else {
                writer.writeDelta(column.toLong() + 1L)
            }
        }
        prevLine = line
        prevColumn = column
        count++
    }

    fun finish(): ByteArray = writer.finish()
}

object GapEliasDeltaCodec {
    fun encode(positions: IntArray): ByteArray {
        require(isStrictlyIncreasing(positions)) { "positions must be strictly increasing" }
        val writer = BitWriter()
        var prev = -1
        for (position in positions) {
            val gap = (position - prev).toLong()
            writer.writeDelta(gap)
            prev = position
        }
        return writer.finish()
    }

    fun decode(bytes: ByteArray, count: Int): IntArray {
        if (count == 0) return IntArray(0)
        val reader = BitReader.fromBytes(bytes)
        val out = IntArray(count)
        var prev = -1
        for (i in 0 until count) {
            val gap = reader.readDelta()
                ?: throw IllegalArgumentException("truncated Elias-δ stream at index $i")
            require(gap <= Int.MAX_VALUE.toLong()) { "position gap does not fit in Int" }
            val next = prev.toLong() + gap
            require(next <= Int.MAX_VALUE.toLong()) { "position overflow in posting" }
            val position = next.toInt()
            out[i] = position
            prev = position
        }
        return out
    }

    /**
     * Encode occurrence payloads for one posting list.
     * Layout per hit: 1-bit same-doc flag; on doc change, Elias-δ docId gap
     * (first gap is docId+1), then absolute Elias-δ (line+1) and (column+1).
     * Within one document, lines are gap-encoded as (lineGap+1). Same-line
     * columns are gap-encoded as (columnGap+1); after a line change the column
     * is absolute as (column+1).
     */
    internal fun encodeOccurrences(occs: List<OccPos>): ByteArray {
        if (occs.isEmpty()) return ByteArray(0)
        val encoder = OccurrencePostingEncoder()
        for (occ in occs) {
            encoder.add(occ.docId, occ.line, occ.column)
        }
        return encoder.finish()
    }

    internal fun decodeOccurrences(bytes: ByteArray, count: Int, limit: Int? = null): List<OccPos> {
        require(count >= 0) { "occurrence count must be non-negative" }
        if (count == 0) return emptyList()
        val expectedSize =
            when (limit) {
                null -> count
                0 -> 0
                else -> minOf(limit, count)
            }
        val out = ArrayList<OccPos>(expectedSize)
        forEachOccurrence(bytes, count, docCount = Int.MAX_VALUE, limit = limit) { docId, line, column ->
            out.add(OccPos(docId = docId, line = line, column = column))
            true
        }
        return out
    }

    /**
     * Walk a posting payload without allocating [OccPos] instances.
     * Optional full-walk helper for docId range checks (search-time validation uses
     * [forEachOccurrence] instead; call this when eagerly validating an entire blob).
     */
    internal fun validateOccurrences(bytes: ByteArray, count: Int, docCount: Int) {
        require(docCount >= 0) { "docCount must be non-negative" }
        forEachOccurrence(bytes, count, docCount, limit = null) { docId, _, _ ->
            require(docId in 0 until docCount) {
                "occurrence docId $docId out of range for $docCount documents"
            }
            true
        }
    }

    internal fun forEachOccurrence(
        bytes: ByteArray,
        count: Int,
        docCount: Int,
        limit: Int?,
        action: (docId: Int, line: Int, column: Int) -> Boolean,
    ) {
        forEachOccurrence(BitReader.fromBytes(bytes), count, docCount, limit, action)
    }

    internal fun forEachOccurrence(
        buffer: ByteBuffer,
        offset: Int,
        length: Int,
        count: Int,
        docCount: Int,
        limit: Int?,
        action: (docId: Int, line: Int, column: Int) -> Boolean,
    ) {
        val slice = buffer.duplicate().order(buffer.order())
        slice.position(offset)
        slice.limit(offset + length)
        forEachOccurrence(BitReader.fromBuffer(slice), count, docCount, limit, action)
    }

    /**
     * Stream occurrences. [limit] null = unlimited; 0 = validate first entry only.
     * [action] should return false to stop early.
     */
    private fun forEachOccurrence(
        reader: BitReader,
        count: Int,
        docCount: Int,
        limit: Int?,
        action: (docId: Int, line: Int, column: Int) -> Boolean,
    ) {
        require(count >= 0) { "occurrence count must be non-negative" }
        require(limit == null || limit >= 0) { "limit must be non-negative" }
        if (count == 0) return
        val maxBits = reader.remainingBits()
        require(count.toLong() <= maxBits) {
            "occurrence count $count exceeds bitstream capacity ($maxBits bits)"
        }
        if (limit == 0) {
            val docIdHolder = IntArray(1)
            val lineHolder = IntArray(1)
            val columnHolder = IntArray(1)
            val (docId, _, _) = decodeOccurrence(reader, index = 0, docIdHolder, lineHolder, columnHolder)
            if (docCount != Int.MAX_VALUE) {
                require(docId in 0 until docCount) {
                    "occurrence docId $docId out of range for $docCount documents"
                }
            }
            return
        }
        val decodeCount =
            when (limit) {
                null -> count
                else -> minOf(limit, count)
            }
        val docIdHolder = IntArray(1)
        val lineHolder = IntArray(1)
        val columnHolder = IntArray(1)
        for (i in 0 until decodeCount) {
            val (docId, line, column) = decodeOccurrence(reader, i, docIdHolder, lineHolder, columnHolder)
            if (docCount != Int.MAX_VALUE) {
                require(docId in 0 until docCount) {
                    "occurrence docId $docId out of range for $docCount documents"
                }
            }
            if (!action(docId, line, column)) return
        }
    }

    private fun decodeOccurrence(
        reader: BitReader,
        index: Int,
        docIdHolder: IntArray,
        lineHolder: IntArray,
        columnHolder: IntArray,
    ): OccPos {
        val sameDoc = reader.readBit()
            ?: throw IllegalArgumentException("truncated occurrence posting at index $index")
        if (index == 0 && sameDoc) {
            throw IllegalArgumentException("invalid occurrence posting: first entry cannot set same-doc")
        }
        if (!sameDoc) {
            val gap = reader.readDelta()
                ?: throw IllegalArgumentException("truncated docId in occurrence posting")
            docIdHolder[0] =
                if (index == 0) {
                    require(gap >= 1L && gap - 1L <= Int.MAX_VALUE.toLong()) {
                        "first docId gap does not fit in Int"
                    }
                    (gap - 1L).toInt()
                } else {
                    require(gap <= Int.MAX_VALUE.toLong()) { "docId gap does not fit in Int" }
                    val next = docIdHolder[0].toLong() + gap
                    require(next <= Int.MAX_VALUE.toLong()) { "docId overflow in occurrence posting" }
                    next.toInt()
                }
            lineHolder[0] = -1
            columnHolder[0] = -1
        }

        if (!sameDoc) {
            lineHolder[0] = readAbsoluteLine(reader)
            columnHolder[0] = readAbsoluteColumn(reader)
        } else {
            val lineGapRaw = reader.readDelta()
                ?: throw IllegalArgumentException("truncated line gap in occurrence posting")
            require(lineGapRaw >= 1L && lineGapRaw - 1L <= Int.MAX_VALUE.toLong()) {
                "invalid line gap in occurrence posting"
            }
            val lineGap = (lineGapRaw - 1L).toInt()
            if (lineGap == 0) {
                val columnGapRaw = reader.readDelta()
                    ?: throw IllegalArgumentException("truncated column gap in occurrence posting")
                require(columnGapRaw >= 1L && columnGapRaw - 1L <= Int.MAX_VALUE.toLong()) {
                    "invalid column gap in occurrence posting"
                }
                val nextColumn = columnHolder[0].toLong() + columnGapRaw - 1L
                require(nextColumn <= Int.MAX_VALUE.toLong()) {
                    "column overflow in occurrence posting"
                }
                columnHolder[0] = nextColumn.toInt()
            } else {
                val nextLine = lineHolder[0].toLong() + lineGap
                require(nextLine <= Int.MAX_VALUE.toLong()) {
                    "line overflow in occurrence posting"
                }
                lineHolder[0] = nextLine.toInt()
                columnHolder[0] = readAbsoluteColumn(reader)
            }
        }
        return OccPos(docId = docIdHolder[0], line = lineHolder[0], column = columnHolder[0])
    }

    private fun readAbsoluteLine(reader: BitReader): Int {
        val lineRaw = reader.readDelta()
            ?: throw IllegalArgumentException("truncated line in occurrence posting")
        require(lineRaw >= 1L && lineRaw - 1L <= Int.MAX_VALUE.toLong()) {
            "invalid line value in occurrence posting"
        }
        return (lineRaw - 1L).toInt()
    }

    private fun readAbsoluteColumn(reader: BitReader): Int {
        val colRaw = reader.readDelta()
            ?: throw IllegalArgumentException("truncated column in occurrence posting")
        require(colRaw >= 1L && colRaw - 1L <= Int.MAX_VALUE.toLong()) {
            "invalid column value in occurrence posting"
        }
        return (colRaw - 1L).toInt()
    }

    private fun isStrictlyIncreasing(positions: IntArray): Boolean {
        if (positions.isEmpty()) return true
        var prev = positions[0]
        for (i in 1 until positions.size) {
            if (positions[i] <= prev) return false
            prev = positions[i]
        }
        return true
    }
}

private class BitWriter(initialCapacity: Int = 256) {
    private var bytes = ByteArray(initialCapacity)
    private var size = 0
    private var bitBuffer = 0L
    private var bufferedBits = 0

    fun writeBit(value: Boolean) {
        writeBits(if (value) 1L else 0L, 1)
    }

    fun writeBits(value: Long, nbits: Int) {
        require(nbits in 1..63) { "bit writes are limited to 63 bits" }
        bitBuffer = (bitBuffer shl nbits) or (value and ((1L shl nbits) - 1L))
        bufferedBits += nbits
        while (bufferedBits >= 8) {
            ensureCapacity(1)
            val shift = bufferedBits - 8
            bytes[size++] = ((bitBuffer ushr shift) and 0xffL).toByte()
            bufferedBits -= 8
            bitBuffer = if (bufferedBits == 0) 0L else bitBuffer and ((1L shl bufferedBits) - 1L)
        }
    }

    fun writeDelta(n: Long) {
        // Positions and occurrence fields are Int-based; 2^31 is the largest
        // encodable first gap/value (Int.MAX_VALUE + 1).
        require(n >= 1 && n <= (1L shl 31))
        val l = floorLog2(n)
        val len = l + 1
        val lenL = floorLog2(len.toLong())
        repeat(lenL) { writeBit(false) }
        writeBits(len.toLong(), lenL + 1)
        if (l > 0) {
            writeBits(n and ((1L shl l) - 1), l)
        }
    }

    private fun ensureCapacity(count: Int) {
        if (size + count > bytes.size) {
            bytes = bytes.copyOf(bytes.size * 2)
        }
    }

    fun finish(): ByteArray {
        if (bufferedBits > 0) {
            ensureCapacity(1)
            bytes[size++] = (bitBuffer shl (8 - bufferedBits)).toByte()
            bitBuffer = 0L
            bufferedBits = 0
        }
        return bytes.copyOf(size)
    }
}

private class BitReader private constructor(
    private val bytes: ByteArray?,
    private val buffer: ByteBuffer?,
    private val bufferBase: Int,
    private val byteCount: Int,
    private val bitLimit: Int,
) {
    private var bitPos = 0
    private var bytePos = 0
    private var bitBuffer = 0L
    private var bufferedBits = 0

    companion object {
        fun fromBytes(bytes: ByteArray): BitReader =
            BitReader(
                bytes = bytes,
                buffer = null,
                bufferBase = 0,
                byteCount = bytes.size,
                bitLimit = bitLimitFromByteCount(bytes.size),
            )

        fun fromBuffer(buffer: ByteBuffer): BitReader =
            BitReader(
                bytes = null,
                buffer = buffer,
                bufferBase = buffer.position(),
                byteCount = buffer.remaining(),
                bitLimit = bitLimitFromByteCount(buffer.remaining()),
            )

        private fun bitLimitFromByteCount(byteCount: Int): Int {
            val bitLimitLong = byteCount.toLong() * 8L
            require(bitLimitLong <= Int.MAX_VALUE) {
                "posting bitstream size $bitLimitLong bits exceeds Int.MAX_VALUE"
            }
            return bitLimitLong.toInt()
        }
    }

    fun position(): Int = bitPos

    fun remainingBits(): Long = (bitLimit - bitPos).toLong().coerceAtLeast(0L)

    fun readBit(): Boolean? = readBits(1)?.let { it == 1L }

    fun readBits(nbits: Int): Long? {
        require(nbits in 1..63) { "bit reads are limited to 63 bits" }
        if (!fill(nbits)) return null
        val shift = bufferedBits - nbits
        val value = (bitBuffer ushr shift) and ((1L shl nbits) - 1L)
        bufferedBits -= nbits
        bitBuffer = if (bufferedBits == 0) 0L else bitBuffer and ((1L shl bufferedBits) - 1L)
        bitPos += nbits
        return value
    }

    private fun fill(nbits: Int): Boolean {
        while (bufferedBits < nbits) {
            if (bytePos >= byteCount) return false
            val byteValue =
                if (bytes != null) {
                    bytes[bytePos].toInt() and 0xff
                } else {
                    buffer!!.get(bufferBase + bytePos).toInt() and 0xff
                }
            bytePos++
            bitBuffer = (bitBuffer shl 8) or byteValue.toLong()
            bufferedBits += 8
        }
        return true
    }

    fun readDelta(): Long? {
        var lenL = 0
        while (true) {
            val bit = readBit() ?: return null
            if (bit) break
            lenL += 1
            // Valid payloads are Int-based, so their Elias length field never
            // exceeds 32 bits and lenL never exceeds floorLog2(32) = 5.
            if (lenL >= 6) return null
        }
        val rest = if (lenL == 0) 0L else (readBits(lenL) ?: return null)
        val len = (1L shl lenL) or rest
        if (len <= 0L || len > 32L) return null
        val l = (len - 1).toInt()
        val low = if (l == 0) 0L else (readBits(l) ?: return null)
        return (1L shl l) or low
    }
}

private fun floorLog2(n: Long): Int {
    require(n >= 1)
    return 63 - n.countLeadingZeroBits()
}
