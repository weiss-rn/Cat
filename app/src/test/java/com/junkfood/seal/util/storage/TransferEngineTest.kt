package com.junkfood.seal.util.storage

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TransferEngineTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { encodeDefaults = true }

    private inner class Store : TransferJournalStore {
        var saved: String? = null
        var rejectCommitOnce = false

        override fun load(): TransferJournal? =
            saved?.let { json.decodeFromString<TransferJournal>(it) }

        override fun save(journal: TransferJournal) {
            if (rejectCommitOnce && journal.entries.any { it.output != null }) {
                rejectCommitOnce = false
                throw IOException("Injected journal commit failure")
            }
            saved = json.encodeToString(journal)
        }
    }

    private class Backend(override val name: String) : TransferBackend {
        val files = linkedMapOf<String, ByteArray>()
        val owners = mutableMapOf<String, String>()
        var failFile: String? = null
        var failCommitOnce = false
        var copyCount = 0

        override suspend fun reserve(relativePath: String): TransferReservation {
            val target =
                (0..1000)
                    .map { "$name/" + collisionName(relativePath.substringAfterLast('/'), it) }
                    .first { it !in files }
            val stage = "$name/.cat-stage-" + UUID.randomUUID()
            val token = UUID.randomUUID().toString()
            files[target] = byteArrayOf()
            files[stage] = byteArrayOf()
            owners[target] = token
            owners[stage] = token
            return TransferReservation(name, stage, target, token)
        }

        override suspend fun copy(
            source: File,
            reservation: TransferReservation,
            onBytes: (Long) -> Unit,
        ): TransferFingerprint {
            copyCount++
            val output =
                object : OutputStream() {
                    override fun write(value: Int) {
                        write(byteArrayOf(value.toByte()), 0, 1)
                    }

                    override fun write(buffer: ByteArray, offset: Int, length: Int) {
                        if (source.name == failFile) {
                            files[reservation.stage] =
                                buffer.copyOfRange(offset, offset + minOf(length, 2))
                            throw IOException("Injected partial copy failure")
                        }
                        files[reservation.stage] =
                            files.getValue(reservation.stage) +
                                buffer.copyOfRange(offset, offset + length)
                    }
                }
            return copyVerifiedStreams(source.inputStream(), output, onBytes)
        }

        override suspend fun verify(reference: String, fingerprint: TransferFingerprint): Boolean =
            files[reference]?.let {
                com.junkfood.seal.util.storage.fingerprint(ByteArrayInputStream(it)) == fingerprint
            } ?: false

        override suspend fun commit(
            reservation: TransferReservation,
            fingerprint: TransferFingerprint,
        ): String {
            check(
                owners[reservation.target] == reservation.ownership &&
                    files.getValue(reservation.target).isEmpty()
            )
            files[reservation.target] = files.getValue(reservation.stage).copyOf()
            if (failCommitOnce) {
                failCommitOnce = false
                throw CancellationException("Interrupted after final write")
            }
            return reservation.target
        }

        override suspend fun cleanup(reservation: TransferReservation, committed: Boolean) {
            val references =
                if (committed) listOf(reservation.stage)
                else listOf(reservation.stage, reservation.target)
            references.forEach { reference ->
                if (reference in files) check(owners[reference] == reservation.ownership)
                files.remove(reference)
                owners.remove(reference)
            }
        }
    }

    private fun source(root: File, name: String, content: String = "verified payload"): File =
        File(root, name).apply {
            parentFile!!.mkdirs()
            writeText(content)
        }

    @Test
    fun partialFailureRetainsOnlyPendingSourcesAndRetryReturnsAllOutputs() = runBlocking {
        val root = temporary.newFolder()
        val a = source(root, "a.mp4")
        val b = source(root, "b.mp4")
        val store = Store()
        val remote = Backend("Shizuku").apply { failFile = "b.mp4" }
        val error =
            try {
                TransferEngine(store, listOf(remote)).transfer(root, "tree")
                error("Expected failure")
            } catch (error: PartialTransferException) {
                error
            }
        assertFalse(a.exists())
        assertTrue(b.exists())
        assertEquals(listOf("Shizuku/a.mp4"), error.completedOutputs)
        assertEquals(listOf(b.absolutePath), error.pendingSources)
        assertEquals(setOf("Shizuku/a.mp4"), remote.files.keys)
        val saf = Backend("SAF")
        val progress = mutableListOf<TransferProgress>()
        val result =
            TransferEngine(store, listOf(remote, saf)).transfer(root, "tree") { progress.add(it) }
        assertEquals(listOf("Shizuku/a.mp4", "SAF/b.mp4"), result)
        assertFalse(b.exists())
        assertEquals(1, progress.first().completedFiles)
        assertEquals(2, progress.last().completedFiles)
        assertEquals(1f, progress.last().fraction)
        assertEquals(result, TransferEngine(store, listOf(remote, saf)).transfer(root, "tree"))
        assertEquals(1, saf.copyCount)
    }

    @Test
    fun failedRemoteFileFallsBackWithoutLosingEarlierRemoteOutput() = runBlocking {
        val root = temporary.newFolder()
        source(root, "a.mp4")
        source(root, "b.mp4")
        val remote = Backend("Shizuku").apply { failFile = "b.mp4" }
        val saf = Backend("SAF")
        assertEquals(
            listOf("Shizuku/a.mp4", "SAF/b.mp4"),
            TransferEngine(Store(), listOf(remote, saf)).transfer(root, "tree"),
        )
        assertEquals(setOf("Shizuku/a.mp4"), remote.files.keys)
    }

    @Test
    fun nullOutputClosesInputAndNeverConfirmsCopy() = runBlocking {
        var closed = false
        val input =
            object : ByteArrayInputStream(byteArrayOf(1)) {
                override fun close() {
                    closed = true
                    super.close()
                }
            }
        try {
            copyVerifiedStreams(input, null)
            fail("Expected null-stream error")
        } catch (_: IOException) {}
        assertTrue(closed)
    }

    @Test
    fun partialStreamErrorClosesBothStreams() = runBlocking {
        var inputClosed = false
        var outputClosed = false
        val input =
            object : ByteArrayInputStream(ByteArray(1024)) {
                override fun close() {
                    inputClosed = true
                    super.close()
                }
            }
        val output =
            object : OutputStream() {
                override fun write(value: Int) {
                    throw IOException("disk full")
                }

                override fun close() {
                    outputClosed = true
                }
            }
        try {
            copyVerifiedStreams(input, output)
            fail("Expected copy failure")
        } catch (_: IOException) {}
        assertTrue(inputClosed)
        assertTrue(outputClosed)
    }

    @Test
    fun closeFailureNeverConfirmsCopy() = runBlocking {
        val output =
            object : ByteArrayOutputStream() {
                override fun close() {
                    throw IOException("Provider close failed")
                }
            }
        try {
            copyVerifiedStreams(ByteArrayInputStream(byteArrayOf(1)), output)
            fail("Expected close failure")
        } catch (_: IOException) {}
    }

    @Test
    fun duplicateReservationsNeverReplaceExistingOrAnotherReservedTarget() = runBlocking {
        val backend = Backend("SAF")
        backend.files["SAF/video.mp4"] = "existing".toByteArray()
        val first = backend.reserve("video.mp4")
        val second = backend.reserve("video.mp4")
        assertEquals("SAF/video (1).mp4", first.target)
        assertEquals("SAF/video (2).mp4", second.target)
        assertNotEquals(first.target, second.target)
        backend.cleanup(first, false)
        assertArrayEquals("existing".toByteArray(), backend.files["SAF/video.mp4"])
        assertTrue(second.target in backend.files)
    }

    @Test
    fun cancellationKeepsSourceAndDurableReservationForRetry() = runBlocking {
        val root = temporary.newFolder()
        val file = source(root, "video.mp4")
        val store = Store()
        val backend = Backend("Shizuku")
        try {
            TransferEngine(store, listOf(backend)).transfer(root, "tree") {
                if (it.bytesCopied > 0) throw CancellationException("User canceled")
            }
            fail("Cancellation was swallowed")
        } catch (_: CancellationException) {}
        assertTrue(file.exists())
        assertNotNull(store.load()!!.entries.single().reservation)
        assertNull(store.load()!!.entries.single().output)
        assertEquals(
            listOf("Shizuku/video.mp4"),
            TransferEngine(store, listOf(backend)).transfer(root, "tree"),
        )
        assertFalse(file.exists())
    }

    @Test
    fun canceledCommitRecoversVerifiedFinalInsteadOfCopyingDuplicate() = runBlocking {
        val root = temporary.newFolder()
        val file = source(root, "video.mp4")
        val store = Store()
        val backend = Backend("Shizuku").apply { failCommitOnce = true }
        try {
            TransferEngine(store, listOf(backend)).transfer(root, "tree")
            fail("Expected cancellation")
        } catch (_: CancellationException) {}
        assertTrue(file.exists())
        assertNotNull(store.load()!!.entries.single().fingerprint)
        assertEquals(
            listOf("Shizuku/video.mp4"),
            TransferEngine(store, listOf(backend)).transfer(root, "tree"),
        )
        assertEquals(1, backend.copyCount)
        assertFalse(file.exists())
    }

    @Test
    fun failedCommitCheckpointRetainsSourceAndRetryReconcilesJournal() = runBlocking {
        val root = temporary.newFolder()
        val file = source(root, "video.mp4")
        val store = Store().apply { rejectCommitOnce = true }
        val backend = Backend("SAF")
        try {
            TransferEngine(store, listOf(backend)).transfer(root, "tree")
            fail("Expected journal failure")
        } catch (_: PartialTransferException) {}
        assertTrue(file.exists())
        assertNull(store.load()!!.entries.single().output)
        assertEquals(
            listOf("SAF/video.mp4"),
            TransferEngine(store, listOf(backend)).transfer(root, "tree"),
        )
        assertEquals(1, backend.copyCount)
        assertFalse(file.exists())
    }

    @Test
    fun changedSameSizeAndMtimeSourceDoesNotResumeAsOriginal() = runBlocking {
        val root = temporary.newFolder()
        val file = source(root, "video.mp4", "original")
        val store = Store()
        val backend = Backend("SAF").apply { failFile = "video.mp4" }
        try {
            TransferEngine(store, listOf(backend)).transfer(root, "tree")
            fail("Expected failure")
        } catch (_: PartialTransferException) {}
        val modified = file.lastModified()
        file.writeText("modified")
        assertTrue(file.setLastModified(modified))
        backend.failFile = null
        try {
            TransferEngine(store, listOf(backend)).transfer(root, "tree")
            fail("Changed source was accepted")
        } catch (_: PartialTransferException) {}
        assertTrue(file.exists())
        assertTrue(backend.files.isEmpty())
    }

    @Test
    fun journalDirectoryIsExcludedAndWrongDestinationFailsClosed() = runBlocking {
        val root = temporary.newFolder()
        source(root, ".cat-transfer/journal.json", "not a source")
        source(root, "video.mp4")
        assertEquals(listOf("video.mp4"), TransferEngine.inventory(root).map { it.name })
        val store = Store()
        store.save(TransferJournal(destination = "original"))
        try {
            TransferEngine(store, listOf(Backend("SAF"))).transfer(root, "other")
            fail("Expected destination mismatch")
        } catch (_: IllegalArgumentException) {}
        assertTrue(File(root, "video.mp4").exists())
    }

    @Test
    fun parentTraversalAndJournalPathsAreRejected() {
        val root = temporary.newFolder()
        listOf(
                "../other",
                "/outside",
                "folder/../other",
                ".cat-transfer/journal.json",
                "folder\\file",
            )
            .forEach {
                try {
                    TransferEngine.sourceFile(root, it)
                    fail("Unsafe path accepted: $it")
                } catch (_: IllegalArgumentException) {}
            }
    }

    @Test
    fun completedOutputMissingOnRetryDoesNotBecomeSuccess() = runBlocking {
        val root = temporary.newFolder()
        source(root, "video.mp4")
        val store = Store()
        val backend = Backend("SAF")
        val outputs = TransferEngine(store, listOf(backend)).transfer(root, "tree")
        backend.files.remove(outputs.single())
        try {
            TransferEngine(store, listOf(backend)).transfer(root, "tree")
            fail("Missing output was accepted")
        } catch (error: PartialTransferException) {
            assertEquals(outputs, error.completedOutputs)
        }
        assertNotNull(store.load())
        assertEquals(1, backend.copyCount)
    }

    @Test
    fun completedBackendUnavailableKeepsJournalAndReturnsFailure() = runBlocking {
        val root = temporary.newFolder()
        source(root, "video.mp4")
        val store = Store()
        val backend = Backend("Shizuku")
        val outputs = TransferEngine(store, listOf(backend)).transfer(root, "tree")
        try {
            TransferEngine(store, listOf(Backend("SAF"))).transfer(root, "tree")
            fail("Unavailable backend was accepted")
        } catch (error: PartialTransferException) {
            assertEquals(outputs, error.completedOutputs)
        }
        assertNotNull(store.load())
    }

    @Test
    fun missingSourceDirectoryFailsRatherThanReturningEmptySuccess() = runBlocking {
        val root = File(temporary.newFolder(), "missing")
        try {
            TransferEngine(Store(), listOf(Backend("SAF"))).transfer(root, "tree")
            fail("Missing staging directory accepted")
        } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun fileJournalRoundTripsAllOutputsAndExcludesItsOwnFiles() {
        val root = temporary.newFolder()
        source(root, "pending.mp4")
        val store = FileTransferJournalStore(root)
        val journal =
            TransferJournal(
                destination = "content://provider/tree/test",
                entries =
                    mutableListOf(
                        TransferEntry(
                            "finished.mp4",
                            4,
                            1,
                            sourceSha256 = "hash",
                            output = "SAF/output",
                            sourceDeleted = true,
                        ),
                        TransferEntry("pending.mp4", 16, 2),
                    ),
            )
        store.save(journal)
        assertEquals(journal, store.load())
        store.save(journal.copy(entries = journal.entries.toMutableList()))
        assertEquals(listOf("pending.mp4"), TransferEngine.inventory(root).map { it.name })
    }
}
