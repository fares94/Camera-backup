package com.bohamed.camerabackup

// Remember hashes only during one operation. Size limits the search. A reused
// match is read again before it can count as a verified copy.
internal class BackupCandidates<T>(files: List<T>, private val sizeOf: (T) -> Long) {
    private class Group<T> {
        val pending = ArrayDeque<T>()
        val hashed = mutableMapOf<String, MutableList<T>>()

        fun remember(hash: String, file: T) {
            hashed.getOrPut(hash) { mutableListOf() }.add(file)
        }

        fun find(expected: String, hash: (T) -> String): T? {
            val previous = hashed[expected]
            if (previous != null) {
                val candidates = previous.iterator()
                while (candidates.hasNext()) {
                    val file = candidates.next()
                    val actual = hash(file)
                    if (actual == expected) return file
                    candidates.remove()
                    remember(actual, file)
                }
            }
            while (pending.isNotEmpty()) {
                val file = pending.removeFirst()
                val actual = hash(file)
                remember(actual, file)
                if (actual == expected) return file
            }
            return null
        }
    }

    private val groups = mutableMapOf<Long, Group<T>>()

    init {
        for (file in files) groups.getOrPut(sizeOf(file)) { Group() }.pending.addLast(file)
    }

    fun hasCandidates(size: Long): Boolean = if (size < 0) groups.isNotEmpty() else size in groups

    fun find(size: Long, expected: String, hash: (T) -> String): T? {
        if (size >= 0) return groups[size]?.find(expected, hash)
        return groups.values.firstNotNullOfOrNull { it.find(expected, hash) }
    }

    fun add(file: T, hash: String) {
        groups.getOrPut(sizeOf(file)) { Group() }.remember(hash, file)
    }
}
