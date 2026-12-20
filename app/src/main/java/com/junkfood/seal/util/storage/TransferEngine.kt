package com.junkfood.seal.util.storage

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

interface TransferJournalStore {
    fun load(): TransferJournal?

    /** Publish a durable recoverable checkpoint or throw without losing the previous checkpoint. */
    fun save(journal: TransferJournal)
}

interface TransferBackend {
    val name: String

    suspend fun reserve(relativePath: String): TransferReservation

    suspend fun copy(
        source: File,
        reservation: TransferReservation,
        onBytes: (Long) -> Unit,
    ): TransferFingerprint

    suspend fun verify(reference: String, fingerprint: TransferFingerprint): Boolean

    /**
     * Commits only into the uniquely reserved, still-owned empty target. No replacement of existing
     * files.
     */
    suspend fun commit(reservation: TransferReservation, fingerprint: TransferFingerprint): String

    /** Never delete an unrelated file; throw when cleanup cannot be confirmed. */
    suspend fun cleanup(reservation: TransferReservation, committed: Boolean)
}

/** Pure, injectable, per-file copy -> verify -> commit -> journal -> delete state machine. */
class TransferEngine(
    private val store: TransferJournalStore,
    private val backends: List<TransferBackend>,
) {
    suspend fun transfer(
        root: File,
        destination: String,
        onProgress: (TransferProgress) -> Unit = {},
    ): List<String> {
        val canonicalRoot = root.canonicalFile
        require(root.isDirectory) { "Missing source directory: $root" }
        val journal = store.load() ?: TransferJournal(destination = destination)
        require(journal.version == 1 && journal.destination == destination) {
            "Transfer journal destination mismatch"
        }
        require(journal.entries.map { it.relativePath }.distinct().size == journal.entries.size) {
            "Duplicate journal source"
        }
        journal.entries.forEach { sourceFile(canonicalRoot, it.relativePath) }
        inventory(canonicalRoot).forEach { file ->
            val relative = file.relativeTo(canonicalRoot).invariantSeparatorsPath
            if (journal.entries.none { it.relativePath == relative }) {
                val bytes = file.length()
                val modified = file.lastModified()
                val identity = fingerprint(file.inputStream())
                check(
                    file.length() == bytes &&
                        file.lastModified() == modified &&
                        identity.bytes == bytes
                ) {
                    "Source changed during inventory"
                }
                journal.entries.add(
                    TransferEntry(relative, bytes, modified, sourceSha256 = identity.sha256)
                )
            }
        }
        store.save(journal)
        fun outputs() = journal.entries.mapNotNull { it.output }.distinct()
        fun pending() =
            journal.entries
                .filter { !it.sourceDeleted }
                .map { sourceFile(canonicalRoot, it.relativePath).absolutePath }
        var failure: Throwable? = null
        val totalBytes = journal.entries.sumOf { it.bytes }
        fun report(entry: TransferEntry?, backend: String, copied: Long = 0) {
            val completed = journal.entries.count { it.output != null && it.sourceDeleted }
            val doneBytes =
                journal.entries.filter { it.output != null && it.sourceDeleted }.sumOf { it.bytes }
            onProgress(
                TransferProgress(
                    completed,
                    journal.entries.size,
                    doneBytes + copied.coerceAtMost(entry?.bytes ?: 0),
                    totalBytes,
                    entry?.relativePath,
                    backend,
                )
            )
        }
        report(null, "")
        for (entry in journal.entries) {
            currentCoroutineContext().ensureActive()
            val source = sourceFile(canonicalRoot, entry.relativePath)
            try {
                if (entry.output != null) {
                    // A durable commit exists. Never fall back and create a duplicate on a retry.
                    val backend =
                        backends.find { it.name == entry.reservation?.backend }
                            ?: throw IOException(
                                "Committed backend unavailable; journal retained for retry"
                            )
                    check(backend.verify(entry.output!!, entry.fingerprint!!)) {
                        "Committed destination unavailable or verification failed"
                    }
                    if (source.exists()) {
                        checkUnchanged(source, entry)
                        check(fingerprint(source.inputStream()) == entry.fingerprint) {
                            "Source contents changed since commit"
                        }
                        check(source.delete()) { "Cannot delete verified source: $source" }
                    }
                    entry.sourceDeleted = true
                    store.save(journal)
                    entry.reservation?.let { reservation ->
                        backends
                            .find { it.name == reservation.backend }
                            ?.cleanup(reservation, committed = true)
                    }
                    report(entry, entry.reservation?.backend.orEmpty())
                    continue
                }
                checkUnchanged(source, entry)
                // Recover an interrupted commit before considering a different backend.
                entry.reservation?.let { reservation ->
                    val backend =
                        backends.find { it.name == reservation.backend }
                            ?: throw IOException(
                                "Pending backend unavailable; reservation retained for retry"
                            )
                    val fingerprint = entry.fingerprint
                    if (fingerprint != null)
                        check(
                            com.junkfood.seal.util.storage.fingerprint(source.inputStream()) ==
                                fingerprint
                        ) {
                            "Source contents changed since staging"
                        }
                    if (fingerprint != null && backend.verify(reservation.target, fingerprint)) {
                        entry.output = reservation.target
                        store.save(journal)
                    } else {
                        backend.cleanup(reservation, committed = false)
                        entry.reservation = null
                        entry.fingerprint = null
                        store.save(journal)
                    }
                }
                if (entry.output == null) {
                    var lastError: Throwable = IOException("No available transfer backend")
                    for (backend in backends) {
                        currentCoroutineContext().ensureActive()
                        try {
                            val reservation = backend.reserve(entry.relativePath)
                            entry.reservation = reservation
                            store.save(journal)
                            val fingerprint =
                                backend.copy(source, reservation) {
                                    report(entry, backend.name, it)
                                }
                            checkUnchanged(source, entry)
                            check(
                                fingerprint.bytes == entry.bytes &&
                                    (entry.sourceSha256 == null ||
                                        fingerprint.sha256 == entry.sourceSha256)
                            ) {
                                "Incomplete or changed source copy"
                            }
                            check(backend.verify(reservation.stage, fingerprint)) {
                                "Staged copy verification failed"
                            }
                            entry.fingerprint = fingerprint
                            store.save(
                                journal
                            ) // Commit intent survives a process death during commit.
                            val output = backend.commit(reservation, fingerprint)
                            check(output == reservation.target) {
                                "Backend changed reserved destination"
                            }
                            check(backend.verify(output, fingerprint)) {
                                "Committed copy verification failed"
                            }
                            entry.output = output
                            store.save(journal) // Only now may the source be deleted.
                            break
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (error: Throwable) {
                            lastError = error
                            // A failed checkpoint after commit is uncertain: retain both source and
                            // reservation. A later retry verifies/reconciles it, never blindly
                            // copies.
                            if (entry.output != null) throw error
                            val reservation = entry.reservation
                            if (reservation != null) {
                                try {
                                    backend.cleanup(reservation, committed = false)
                                    entry.reservation = null
                                    entry.fingerprint = null
                                    store.save(journal)
                                } catch (cleanup: CancellationException) {
                                    throw cleanup
                                } catch (cleanup: Throwable) {
                                    error.addSuppressed(cleanup)
                                    throw error
                                }
                            }
                        }
                    }
                    if (entry.output == null) throw lastError
                }
                checkUnchanged(source, entry)
                check(fingerprint(source.inputStream()) == entry.fingerprint) {
                    "Source contents changed since copy"
                }
                currentCoroutineContext().ensureActive()
                check(source.delete()) { "Cannot delete verified source: $source" }
                entry.sourceDeleted = true
                store.save(journal)
                entry.reservation?.let { reservation ->
                    backends
                        .find { it.name == reservation.backend }
                        ?.cleanup(reservation, committed = true)
                }
                report(entry, entry.reservation?.backend.orEmpty())
            } catch (cancel: CancellationException) {
                // Reservation and commit intent are already durable. Do not erase a possibly
                // committed target. Remote lifecycle cancellation is handled by the backend.
                throw cancel
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        failure?.let { throw PartialTransferException(outputs(), pending(), it) }
        report(null, "")
        return outputs()
    }

    private fun checkUnchanged(source: File, entry: TransferEntry) {
        check(
            source.isFile &&
                source.length() == entry.bytes &&
                source.lastModified() == entry.modified
        ) {
            "Pending source missing or changed: $source"
        }
    }

    companion object {
        const val JOURNAL_DIRECTORY = ".cat-transfer"

        fun sourceFile(root: File, relative: String): File {
            require(
                relative.isNotEmpty() &&
                    relative.split('/').none {
                        it.isEmpty() || it == "." || it == ".." || it == JOURNAL_DIRECTORY
                    }
            ) {
                "Unsafe source path"
            }
            require(!relative.contains('\\') && relative.none { it.code < 32 }) {
                "Unsafe source path"
            }
            val file = File(root, relative)
            val canonical = file.canonicalFile
            require(
                canonical.path.startsWith(
                    root.canonicalFile.path.trimEnd(File.separatorChar) + File.separator
                ) && canonical != root.canonicalFile && canonical.absolutePath == file.absolutePath
            ) {
                "Source escapes directory or uses a symbolic link"
            }
            return file
        }

        fun inventory(root: File): List<File> =
            root
                .walkTopDown()
                .onEnter { directory ->
                    if (directory != root && directory.name == JOURNAL_DIRECTORY) false
                    else {
                        require(
                            directory.canonicalFile == directory.absoluteFile &&
                                (directory.canonicalFile == root.canonicalFile ||
                                    directory.canonicalPath.startsWith(
                                        root.canonicalPath.trimEnd(File.separatorChar) +
                                            File.separator
                                    ))
                        ) {
                            "Source directory uses a symbolic link or escapes staging"
                        }
                        true
                    }
                }
                .filter { it.isFile }
                .map { sourceFile(root, it.relativeTo(root).invariantSeparatorsPath) }
                .sortedBy { it.relativeTo(root).invariantSeparatorsPath }
                .toList()
    }
}

/** Closing either stream may fail; no copy is confirmed until both close successfully. */
suspend fun copyVerifiedStreams(
    input: InputStream?,
    output: OutputStream?,
    onBytes: (Long) -> Unit = {},
): TransferFingerprint {
    if (input == null || output == null) {
        try {
            input?.close()
        } finally {
            output?.close()
        }
        throw IOException("Provider returned a null stream")
    }
    val digest = MessageDigest.getInstance("SHA-256")
    var bytes = 0L
    input.use { source ->
        output.use { target ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = source.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                target.write(buffer, 0, count)
                digest.update(buffer, 0, count)
                bytes += count
                onBytes(bytes)
            }
            target.flush()
        }
    }
    return TransferFingerprint(bytes, digest.digest().joinToString("") { "%02x".format(it) })
}

suspend fun fingerprint(input: InputStream?): TransferFingerprint =
    copyVerifiedStreams(
        input,
        object : OutputStream() {
            override fun write(value: Int) {}

            override fun write(buffer: ByteArray, offset: Int, length: Int) {}
        },
    )
