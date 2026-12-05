package com.example.gradle.mcp.dependency

/**
 * Exact-name dictionary used by the locate index.
 *
 * [internSpan] avoids materializing a String for repeated source identifiers: open-addressed
 * slots compare the source characters in place and allocate only the first occurrence of a name.
 */
class NameDictionary {
    private var table = IntArray(INITIAL_CAPACITY) { EMPTY_SLOT }
    private val hashes = ArrayList<Int>()
    private val idToName = ArrayList<String>()

    fun intern(name: String): Int = internSpan(name, 0, name.length)

    /**
     * Intern `source[start..end)` without allocating when the name already exists.
     */
    internal fun internSpan(source: String, start: Int, end: Int): Int {
        require(start >= 0 && end >= start && end <= source.length) {
            "identifier span must be within source"
        }
        val hash = hashSpan(source, start, end)
        ensureCapacityForInsert()
        var slot = hash and (table.size - 1)
        while (true) {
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
                return newId
            }
            if (hashes[id] == hash && equalsSpan(idToName[id], source, start, end)) {
                return id
            }
            slot = (slot + 1) and (table.size - 1)
        }
    }

    fun lookup(name: String): Int? {
        if (idToName.isEmpty()) return null
        val hash = hashSpan(name, 0, name.length)
        var slot = hash and (table.size - 1)
        while (true) {
            val id = table[slot]
            if (id == EMPTY_SLOT) return null
            if (hashes[id] == hash && idToName[id] == name) return id
            slot = (slot + 1) and (table.size - 1)
        }
    }

    fun size(): Int = idToName.size

    fun names(): List<String> = idToName.toList()

    internal fun forEachName(action: (String) -> Unit) {
        idToName.forEach(action)
    }

    private fun ensureCapacityForInsert() {
        if ((idToName.size + 1).toLong() * LOAD_DENOMINATOR < table.size.toLong() * LOAD_NUMERATOR) return
        val oldTable = table
        table = IntArray(table.size * 2) { EMPTY_SLOT }
        for (id in oldTable) {
            if (id == EMPTY_SLOT) continue
            var slot = hashes[id] and (table.size - 1)
            while (table[slot] != EMPTY_SLOT) {
                slot = (slot + 1) and (table.size - 1)
            }
            table[slot] = id
        }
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

    private companion object {
        const val INITIAL_CAPACITY = 1024
        const val EMPTY_SLOT = -1
        const val LOAD_NUMERATOR = 2
        const val LOAD_DENOMINATOR = 3
    }
}
