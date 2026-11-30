package com.bohamed.camerabackup

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class BackupCandidatesTest {
    private class File(var bytes: ByteArray, var reads: Int = 0) {
        constructor(vararg bytes: Int) : this(bytes.map(Int::toByte).toByteArray())
        val size get() = bytes.size.toLong()
        fun digest(): String {
            reads++
            return sha256(ByteArrayInputStream(bytes))
        }
    }

    @Test fun fullBackupHasNoCandidateAndNewCopyIsVerifiedOnReuse() {
        val file = File(1, 2, 3)
        val digest = file.digest()
        val index = BackupCandidates(emptyList(), File::size)

        assertFalse(index.hasCandidates(file.size))
        index.add(file, digest)
        assertSame(file, index.find(file.size, digest, File::digest))
        assertEquals(2, file.reads)
    }

    @Test fun incrementalSearchDoesNotReadFilesWithUnrelatedSizes() {
        val existing = File(1, 2, 3)
        val unrelated = File(4, 5)
        val index = BackupCandidates(listOf(existing, unrelated), File::size)

        assertSame(existing, index.find(3, File(1, 2, 3).digest(), File::digest))
        assertNull(index.find(3, File(4, 5, 6).digest(), File::digest))
        assertFalse(index.hasCandidates(4))
        assertEquals(1, existing.reads)
        assertEquals(0, unrelated.reads)
    }

    @Test fun sameSizeSourceChangeDoesNotMatchTheOldBackup() {
        val source = File(1, 2)
        val destination = File(1, 2)
        val index = BackupCandidates(listOf(destination), File::size)

        assertSame(destination, index.find(2, source.digest(), File::digest))
        source.bytes[0] = 9
        assertNull(index.find(2, source.digest(), File::digest))
    }

    @Test fun changedDestinationInvalidatesAPreviousMatchAndFallsBackToAnotherCopy() {
        val original = File(1, 2)
        val first = File(1, 2)
        val second = File(1, 2)
        val index = BackupCandidates(listOf(first, second), File::size)
        val digest = original.digest()

        assertSame(first, index.find(2, digest, File::digest))
        first.bytes[0] = 8
        assertSame(second, index.find(2, digest, File::digest))
        second.bytes[0] = 9
        assertNull(index.find(2, digest, File::digest))
    }

    @Test fun unknownSourceSizeStillRequiresMatchingContents() {
        val destination = File(7, 3, 4)
        val index = BackupCandidates(listOf(destination), File::size)

        assertNull(index.find(-1, File(7, 3, 5).digest(), File::digest))
        assertSame(destination, index.find(-1, File(7, 3, 4).digest(), File::digest))
    }
}
