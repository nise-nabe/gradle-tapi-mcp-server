package com.example.gradle.mcp.dependency

import java.util.TreeMap

/**
 * Exact-name dictionary used by the locate index.
 *
 * [internSpan] avoids materializing a String for repeated source identifiers: open-addressed
 * slots compare the source characters in place and allocate only the first occurrence of a name.
 * Mixed double hashing keeps structured but non-colliding names well distributed. If probing
 * detects a collision/cluster attack, the dictionary permanently falls back to a balanced tree
 * map. The normal path keeps the compact representation, while the fallback bounds insertion
 * and lookup cost independently of hash quality.
 */
class NameDictionary {
    private var table = IntArray(INITIAL_CAPACITY) { EMPTY_SLOT }
    private val hashes = ArrayList<Int>()
    private val idToName = ArrayList<String>()
    private var fallbackIndex: TreeMap<String, Int>? = null
    private var openProbeDebt = 0

    internal val usesFallbackIndex: Boolean
        get() = fallbackIndex != null

    fun intern(name: String): Int = internSpan(name, 0, name.length)

    /**
     * Intern `source[start..end)` without allocating when the name already exists.
     */
    internal fun internSpan(source: String, start: Int, end: Int): Int {
        require(start >= 0 && end >= start && end <= source.length) {
            "identifier span must be within source"
        }
        if (fallbackIndex != null) {
            return internFallbackSpan(source, start, end)
        }
        val hash = hashSpan(source, start, end)
        if (!ensureCapacityForInsert()) {
            migrateToFallbackIndex()
            return internFallbackSpan(source, start, end)
        }
        val probeHash = mix32(hash)
        var slot = probeHash and (table.size - 1)
        val step = probeStep(probeHash)
        var probes = 0
        while (true) {
            probes += 1
            if (probes > MAX_PROBES_PER_OPERATION) {
                migrateToFallbackIndex()
                return internFallbackSpan(source, start, end)
            }
            val id = table[slot]
            if (id == EMPTY_SLOT) {
                val name =
                    if (start == 0 && end == source.length) {
                        source
                    } else {
                        source.substring(start, end)
                    }
                val newId = idToName.size
                idToName.add(name)
                hashes.add(hash)
                table[slot] = newId
                recordOpenProbeWork(probes)
                return newId
            }
            if (hashes[id] == hash && equalsSpan(idToName[id], source, start, end)) {
                recordOpenProbeWork(probes)
                return id
            }
            slot = (slot + step) and (table.size - 1)
        }
    }

    fun lookup(name: String): Int? {
        fallbackIndex?.let { return it[name] }
        if (idToName.isEmpty()) return null
        val hash = hashSpan(name, 0, name.length)
        val probeHash = mix32(hash)
        var slot = probeHash and (table.size - 1)
        val step = probeStep(probeHash)
        while (true) {
            val id = table[slot]
            if (id == EMPTY_SLOT) return null
            if (hashes[id] == hash && idToName[id] == name) return id
            slot = (slot + step) and (table.size - 1)
        }
    }

    fun size(): Int = idToName.size

    fun names(): List<String> = idToName.toList()

    internal fun forEachName(action: (String) -> Unit) {
        idToName.forEach(action)
    }

    /**
     * Returns false when rehashing itself shows a collision/cluster pattern and the caller
     * must migrate to the fallback instead. Build the replacement table separately so an
     * aborted rehash leaves the old table intact.
     */
    private fun ensureCapacityForInsert(): Boolean {
        if ((idToName.size + 1).toLong() * LOAD_DENOMINATOR < table.size.toLong() * LOAD_NUMERATOR) return true
        val oldTable = table
        val newTable = IntArray(table.size * 2) { EMPTY_SLOT }
        val resizeProbeBudget = maxOf(INITIAL_CAPACITY, idToName.size * RESIZE_PROBE_FACTOR)
        var probes = 0
        for (id in oldTable) {
            if (id == EMPTY_SLOT) continue
            val probeHash = mix32(hashes[id])
            var slot = probeHash and (newTable.size - 1)
            val step = probeStep(probeHash)
            while (newTable[slot] != EMPTY_SLOT) {
                probes += 1
                if (probes > resizeProbeBudget) {
                    return false
                }
                slot = (slot + step) and (newTable.size - 1)
            }
            newTable[slot] = id
        }
        table = newTable
        return true
    }

    private fun recordOpenProbeWork(probes: Int) {
        openProbeDebt = maxOf(0, openProbeDebt + probes - OPEN_PROBE_ALLOWANCE)
        if (openProbeDebt > OPEN_PROBE_DEBT_LIMIT) {
            migrateToFallbackIndex()
        }
    }

    private fun migrateToFallbackIndex() {
        if (fallbackIndex != null) return
        val migrated = TreeMap<String, Int>()
        idToName.forEachIndexed { id, name ->
            migrated[name] = id
        }
        fallbackIndex = migrated
    }

    private fun internFallbackSpan(source: String, start: Int, end: Int): Int {
        val index = requireNotNull(fallbackIndex)
        val name =
            if (start == 0 && end == source.length) {
                source
            } else {
                source.substring(start, end)
            }
        index[name]?.let { return it }
        val newId = idToName.size
        idToName.add(name)
        hashes.add(hashSpan(source, start, end))
        index[name] = newId
        return newId
    }

    private fun hashSpan(source: String, start: Int, end: Int): Int {
        var hash = 0
        for (index in start until end) {
            hash = 31 * hash + source[index].code
        }
        return hash
    }

    private fun equalsSpan(name: String, source: String, start: Int, end: Int): Boolean {
        if (name.length != end - start) return false
        for (index in name.indices) {
            if (name[index] != source[start + index]) return false
        }
        return true
    }

    /** Murmur3-style finalizer: removes structured low-bit clusters from sequential names. */
    private fun mix32(value: Int): Int {
        var hash = value
        hash = hash xor (hash ushr 16)
        hash *= 0x7feb352d
        hash = hash xor (hash ushr 15)
        hash *= 0x846ca68bL.toInt()
        hash = hash xor (hash ushr 16)
        return hash
    }

    /** Odd steps are coprime with the power-of-two table size, so probing visits every slot. */
    private fun probeStep(probeHash: Int): Int =
        (probeHash ushr 16) or 1

    private companion object {
        const val INITIAL_CAPACITY = 1024
        const val EMPTY_SLOT = -1
        const val LOAD_NUMERATOR = 2
        const val LOAD_DENOMINATOR = 3
        /** Equal mixed hashes follow the same probe sequence; cap one operation's chain walk. */
        const val MAX_PROBES_PER_OPERATION = 64

        /**
         * Attackers can stay below the per-operation cap by repeating a small collision set.
         * Count sustained excess probe work instead; ordinary low-probe operations reduce the
         * debt, but never below zero, so old non-attack work cannot hide a later attack.
         */
        const val OPEN_PROBE_ALLOWANCE = 4
        const val OPEN_PROBE_DEBT_LIMIT = 1024

        /** Rehashing is linear for well distributed keys; a large multiple of that is suspicious. */
        const val RESIZE_PROBE_FACTOR = 16
    }
}
