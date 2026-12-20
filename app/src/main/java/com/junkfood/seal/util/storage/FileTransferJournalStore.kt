package com.junkfood.seal.util.storage

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Injectable filesystem operations make interrupted publishing testable on a plain JVM. */
interface JournalCheckpointOperations {
    fun writeSynced(file: File, bytes: ByteArray)

    fun rename(source: File, destination: File): Boolean

    fun delete(file: File): Boolean

    /** JVM File has no portable directory fsync; Android production overrides this. */
    fun syncDirectory(directory: File) {}
}

object DefaultJournalCheckpointOperations : JournalCheckpointOperations {
    override fun writeSynced(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { stream ->
            stream.write(bytes)
            stream.flush()
            stream.fd.sync()
        }
    }

    override fun rename(source: File, destination: File): Boolean = source.renameTo(destination)

    override fun delete(file: File): Boolean = !file.exists() || file.delete()
}

/**
 * Recoverable checkpoint publishing, NOT a claim of portable atomic replacement: write/fsync .new
 * -> move old checkpoint to .bak -> move .new to the now-absent target. A valid published target
 * wins; otherwise .bak is restored. An uncommitted .new is NEVER trusted. The previous checkpoint
 * is retained until its replacement is synced and recoverable. Production supplies an app-private
 * noBackup state root and directory-fsync operations. The source-local default is for
 * injectable/pure tests only; shared legacy journals are never imported when a private state root
 * is supplied (they cannot authorize destination ownership).
 */
class FileTransferJournalStore(
    root: File,
    privateStateRoot: File? = null,
    private val operations: JournalCheckpointOperations = DefaultJournalCheckpointOperations,
) : TransferJournalStore {
    internal val stateDirectory: File =
        if (privateStateRoot == null) {
            File(root.canonicalFile, TransferEngine.JOURNAL_DIRECTORY)
        } else {
            val key =
                MessageDigest.getInstance("SHA-256")
                    .digest(root.canonicalPath.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
            File(File(privateStateRoot.canonicalFile, "storage-transfers"), key)
        }
    private val journal = File(stateDirectory, "journal.json")
    private val temporary = File(stateDirectory, "journal.new")
    private val backup = File(stateDirectory, "journal.bak")
    private val json = Json { encodeDefaults = true }
    private val lock = locks.getOrPut(stateDirectory.absolutePath) { Any() }

    init {
        if (privateStateRoot != null) {
            val source = root.canonicalFile
            require(
                stateDirectory != source &&
                    !stateDirectory.path.startsWith(
                        source.path.trimEnd(File.separatorChar) + File.separator
                    )
            ) {
                "Production journal state must not be stored in the shared staging directory"
            }
        }
    }

    override fun load(): TransferJournal? =
        synchronized(lock) {
            validateDirectory()
            recover()
        }

    override fun save(journal: TransferJournal) =
        synchronized(lock) {
            validateDirectory()
            val createdDirectory = !stateDirectory.isDirectory
            if (createdDirectory && !stateDirectory.mkdirs())
                throw IOException("Cannot create transfer journal directory")
            if (createdDirectory) {
                stateDirectory.parentFile?.let { operations.syncDirectory(it) }
                stateDirectory.parentFile?.parentFile?.let { operations.syncDirectory(it) }
            }
            recover()
            val bytes = json.encodeToString(journal).toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_BYTES) { "Oversized transfer journal" }
            operations.writeSynced(temporary, bytes)
            operations.syncDirectory(stateDirectory)
            if (this.journal.exists()) {
                if (!operations.rename(this.journal, backup))
                    throw IOException("Cannot preserve previous transfer checkpoint")
                operations.syncDirectory(stateDirectory)
            }
            if (!operations.rename(temporary, this.journal)) {
                val error =
                    IOException(
                        "Cannot publish transfer checkpoint; previous checkpoint retained for recovery"
                    )
                try {
                    recover()
                } catch (recovery: Exception) {
                    error.addSuppressed(recovery)
                }
                throw error
            }
            // Keep .bak if directory sync fails: load can reconcile the two complete checkpoints.
            operations.syncDirectory(stateDirectory)
            if (backup.exists()) {
                if (!operations.delete(backup))
                    throw IOException("Cannot clean up previous transfer checkpoint")
                operations.syncDirectory(stateDirectory)
            }
        }

    private fun recover(): TransferJournal? {
        if (backup.exists()) {
            val published =
                if (journal.exists()) runCatching { readCheckpoint(journal) }.getOrNull() else null
            if (published != null) {
                operations.syncDirectory(stateDirectory)
                if (!operations.delete(backup))
                    throw IOException("Cannot clean up recovered transfer checkpoint")
                operations.syncDirectory(stateDirectory)
                return published
            }
            val previous = readCheckpoint(backup) // Validate before removing a corrupt replacement.
            if (journal.exists() && !operations.delete(journal))
                throw IOException("Cannot remove invalid transfer checkpoint")
            if (!operations.rename(backup, journal))
                throw IOException("Cannot restore previous transfer checkpoint; backup retained")
            operations.syncDirectory(stateDirectory)
            return previous
        }
        return if (journal.exists()) readCheckpoint(journal) else null
    }

    private fun readCheckpoint(file: File): TransferJournal {
        require(file.isFile && file.length() <= MAX_BYTES) {
            "Unsafe or oversized transfer journal"
        }
        return json.decodeFromString<TransferJournal>(file.readText())
    }

    private fun validateDirectory() {
        require(stateDirectory.canonicalFile == stateDirectory.absoluteFile) {
            "Transfer journal directory is a symbolic link"
        }
        listOf(journal, temporary, backup).forEach {
            require(it.canonicalFile == it.absoluteFile) {
                "Transfer checkpoint is a symbolic link"
            }
        }
    }

    companion object {
        private const val MAX_BYTES = 16 * 1024 * 1024
        private val locks = ConcurrentHashMap<String, Any>()
    }
}
