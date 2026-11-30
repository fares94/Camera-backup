package com.bohamed.camerabackup

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class BackupTransactionTest {
    @Test fun cancelledCopyDiscardsOnlyTheTemporaryFile() {
        val discarded = mutableListOf<String>()
        assertThrows(Cancelled::class.java) {
            backupTransaction("temporary", { discarded.add(it) }) { throw Cancelled() }
        }
        assertEquals(listOf("temporary"), discarded)
    }

    @Test fun verificationFailureAfterRenameDiscardsTheFinalFile() {
        val discarded = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            backupTransaction("temporary", { discarded.add(it) }) { renamed ->
                renamed("destination")
                error("SHA-256 mismatch")
            }
        }
        assertEquals(listOf("destination"), discarded)
    }

    @Test fun disconnectedDriveDoesNotHideTheOriginalFailure() {
        val unplugged = IOException("USB disconnected")
        var attemptedCleanup = false
        val reported = assertThrows(IOException::class.java) {
            backupTransaction("temporary", {
                attemptedCleanup = true
                throw IOException("USB unavailable for cleanup")
            }) { throw unplugged }
        }
        assertSame(unplugged, reported)
        assertTrue(attemptedCleanup)
    }

    @Test fun verifiedCopyIsRetained() {
        val result = backupTransaction("temporary", { fail("A committed file must be retained") }) { renamed ->
            renamed("destination")
            "verified"
        }
        assertEquals("verified", result)
    }
}
