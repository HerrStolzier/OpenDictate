package app.opendictate.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class RecoveryStoreTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun keepsAtMostFiveNewestRecordings() {
        var now = 1_000_000L
        val recoveryDir = tempFolder.newFolder("recovery")
        val store = RecoveryStore(recoveryDir, clockMs = { now })

        val source = tempFolder.newFile("sample.wav")
        source.writeBytes(byteArrayOf(1, 2, 3, 4))

        repeat(7) { idx ->
            now += 1_000L
            store.saveCopy(source)
            assertTrue(idx < 7)
        }

        val valid = store.listValid()
        assertEquals(RecoveryStore.MAX_RECORDINGS, valid.size)
        val timestamps = valid.map { it.createdAtMs }
        assertEquals(timestamps.sortedDescending(), timestamps)
        assertEquals(1_007_000L, valid.first().createdAtMs)
        assertEquals(1_003_000L, valid.last().createdAtMs)
    }

    @Test
    fun prunesEntriesOlderThan24HoursAtAccessTime() {
        var now = 10_000_000L
        val recoveryDir = tempFolder.newFolder("recovery-ttl")
        val store = RecoveryStore(recoveryDir, clockMs = { now })

        val source = tempFolder.newFile("ttl.wav")
        source.writeBytes(byteArrayOf(5, 6, 7, 8))

        store.saveCopy(source)
        now += RecoveryStore.MAX_AGE_MS + 1L
        val valid = store.listValid()
        assertTrue(valid.isEmpty())
        assertEquals(0, recoveryDir.listFiles()?.size ?: 0)
    }

    @Test
    fun preservesSourceWhenRecoveryDirectoryCannotBeCreated() {
        val blockingFile = tempFolder.newFile("not-a-directory")
        val store = RecoveryStore(File(blockingFile, "nested"))
        val source = tempFolder.newFile("keep-me.wav")
        source.writeBytes(byteArrayOf(9, 8, 7))

        var threw = false
        try {
            store.saveCopy(source)
        } catch (_: IOException) {
            threw = true
        }

        assertTrue(threw)
        assertTrue("Original WAV must remain intact when recovery copy fails", source.isFile)
        assertEquals(3L, source.length())
    }
}
