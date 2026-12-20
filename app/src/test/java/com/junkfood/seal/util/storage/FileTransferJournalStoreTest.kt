package com.junkfood.seal.util.storage

import java.io.File
import java.io.IOException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileTransferJournalStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { encodeDefaults = true }

    private fun journal(destination: String) = TransferJournal(destination = destination)

    private class Faults : JournalCheckpointOperations by DefaultJournalCheckpointOperations {
        var failWrite = false
        var failPublish = false

        override fun writeSynced(file: File, bytes: ByteArray) {
            if (failWrite) {
                file.writeText("partial checkpoint")
                throw IOException("Injected write failure")
            }
            DefaultJournalCheckpointOperations.writeSynced(file, bytes)
        }

        override fun rename(source: File, destination: File): Boolean {
            if (failPublish && source.name == "journal.new" && destination.name == "journal.json")
                return false
            // Emulate Windows explicitly: rename never replaces an existing destination.
            if (destination.exists()) return false
            return source.renameTo(destination)
        }
    }

    @Test
    fun repeatedSavePublishesWithoutRenameOverExistingTarget() {
        val root = temporary.newFolder()
        val store = FileTransferJournalStore(root, operations = Faults())
        repeat(8) { index ->
            store.save(journal("destination-" + index))
            assertEquals(journal("destination-" + index), store.load())
        }
        assertFalse(File(store.stateDirectory, "journal.bak").exists())
    }

    @Test
    fun interruptedBeforePublishRestoresPreviousCheckpointAndIgnoresNew() {
        val root = temporary.newFolder()
        val store = FileTransferJournalStore(root)
        val previous = journal("previous")
        store.save(previous)
        val current = File(store.stateDirectory, "journal.json")
        val backup = File(store.stateDirectory, "journal.bak")
        val pending = File(store.stateDirectory, "journal.new")
        DefaultJournalCheckpointOperations.writeSynced(
            pending,
            json.encodeToString(journal("uncommitted")).toByteArray(),
        )
        assertTrue(current.renameTo(backup))
        assertEquals(previous, FileTransferJournalStore(root).load())
        assertTrue(current.exists())
        assertFalse(backup.exists())
        assertTrue(pending.exists())
    }

    @Test
    fun interruptedAfterPublishUsesNewValidCheckpointAndRemovesBackup() {
        val root = temporary.newFolder()
        val store = FileTransferJournalStore(root)
        store.save(journal("previous"))
        val current = File(store.stateDirectory, "journal.json")
        val backup = File(store.stateDirectory, "journal.bak")
        assertTrue(current.renameTo(backup))
        DefaultJournalCheckpointOperations.writeSynced(
            current,
            json.encodeToString(journal("published")).toByteArray(),
        )
        assertEquals(journal("published"), FileTransferJournalStore(root).load())
        assertFalse(backup.exists())
    }

    @Test
    fun corruptPublishedCheckpointRecoversValidatedBackup() {
        val root = temporary.newFolder()
        val store = FileTransferJournalStore(root)
        store.save(journal("previous"))
        val current = File(store.stateDirectory, "journal.json")
        assertTrue(current.renameTo(File(store.stateDirectory, "journal.bak")))
        current.writeText("corrupted replacement")
        assertEquals(journal("previous"), FileTransferJournalStore(root).load())
    }

    @Test
    fun failedPublishPreservesPreviousSaveAndCanRetry() {
        val faults = Faults()
        val root = temporary.newFolder()
        val store = FileTransferJournalStore(root, operations = faults)
        store.save(journal("previous"))
        faults.failPublish = true
        try {
            store.save(journal("failed"))
            fail("Expected publish failure")
        } catch (_: IOException) {}
        assertEquals(journal("previous"), store.load())
        faults.failPublish = false
        store.save(journal("retry"))
        assertEquals(journal("retry"), store.load())
    }

    @Test
    fun failedWriteLeavesPreviousCheckpointUntouched() {
        val faults = Faults()
        val root = temporary.newFolder()
        val store = FileTransferJournalStore(root, operations = faults)
        store.save(journal("previous"))
        faults.failWrite = true
        try {
            store.save(journal("failed"))
            fail("Expected write failure")
        } catch (_: IOException) {}
        assertEquals(journal("previous"), store.load())
    }

    @Test
    fun firstUncommittedTemporaryCheckpointIsNeverPromoted() {
        val root = temporary.newFolder()
        val store = FileTransferJournalStore(root)
        store.stateDirectory.mkdirs()
        File(store.stateDirectory, "journal.new")
            .writeText(json.encodeToString(journal("forged or incomplete")))
        assertNull(store.load())
    }

    @Test
    fun privateStateIsKeyedByCanonicalSourceAndNeverReadsForgedSharedJournal() {
        val root = temporary.newFolder("shared-staging")
        val privateRoot = temporary.newFolder("private-no-backup")
        val legacy = File(root, TransferEngine.JOURNAL_DIRECTORY).apply { mkdirs() }
        val forged =
            File(legacy, "journal.json").apply { writeText("forged shared reservation ownership") }
        File(root, "pending.mp4").writeText("retained source")
        val store = FileTransferJournalStore(root, privateRoot)
        assertNull(store.load()) // Do not parse/import even malformed shared data.
        store.save(journal("trusted"))
        assertTrue(store.stateDirectory.path.startsWith(privateRoot.canonicalPath + File.separator))
        assertFalse(store.stateDirectory.path.startsWith(root.canonicalPath + File.separator))
        assertEquals(
            store.stateDirectory,
            FileTransferJournalStore(File(root, "."), privateRoot).stateDirectory,
        )
        assertNotEquals(
            store.stateDirectory,
            FileTransferJournalStore(temporary.newFolder("other-source"), privateRoot)
                .stateDirectory,
        )
        assertEquals(journal("trusted"), FileTransferJournalStore(root, privateRoot).load())
        assertEquals("forged shared reservation ownership", forged.readText())
        assertEquals(listOf("pending.mp4"), TransferEngine.inventory(root).map { it.name })
    }

    @Test
    fun privateStateRootInsideSharedStagingFailsClosed() {
        val root = temporary.newFolder()
        try {
            FileTransferJournalStore(root, File(root, "not-private"))
            fail("Shared journal state accepted")
        } catch (_: IllegalArgumentException) {}
    }
}
