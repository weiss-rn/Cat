package com.junkfood.seal.util.storage

import android.content.Context
import android.net.Uri
import com.junkfood.seal.util.PreferenceUtil.getBoolean
import com.junkfood.seal.util.SHIZUKU_MOVE_ENABLED
import com.junkfood.seal.util.ShizukuFileAccess
import com.junkfood.seal.util.transferResult
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

object StorageTransfers {
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun move(
        context: Context,
        root: File,
        tree: Uri,
        onProgress: (TransferProgress) -> Unit,
    ): Result<List<String>> = transferResult {
        withContext(Dispatchers.IO) {
            // Downloads/retries for the same source must not race their journal or unlink twice.
            locks
                .getOrPut(root.canonicalPath) { Mutex() }
                .withLock {
                    val backends = mutableListOf<TransferBackend>()
                    val path = ShizukuFileAccess.resolveTreeUriRealPath(tree)
                    if (
                        SHIZUKU_MOVE_ENABLED.getBoolean() &&
                            ShizukuFileAccess.isReadyForFileOps() &&
                            path != null
                    ) {
                        backends.add(ShizukuTransferBackend(path))
                    }
                    backends.add(SafTransferBackend(context, tree))
                    TransferEngine(
                            FileTransferJournalStore(
                                root,
                                context.noBackupFilesDir,
                                AndroidJournalCheckpointOperations,
                            ),
                            backends,
                        )
                        .transfer(root, tree.toString(), onProgress)
                }
        }
    }

    suspend fun probe(context: Context, tree: Uri): Result<DestinationProbe> = transferResult {
        withContext(Dispatchers.IO) {
            val path = ShizukuFileAccess.resolveTreeUriRealPath(tree)
            val details = mutableListOf<String>()
            val source = File.createTempFile("cat-storage-probe-", ".tmp", context.cacheDir)
            var failure: Throwable? = null
            try {
                source.writeBytes("Cat storage write/read probe".toByteArray(Charsets.UTF_8))
                val saf =
                    probeAttempt { SafTransferBackend(context, tree) }
                        .let { backend ->
                            if (backend.first != null) probeBackend(backend.first!!, source)
                            else ProbeAttempt(false, true, backend.second.orEmpty())
                        }
                val appAccess = saf.accessed
                var cleanupComplete = saf.cleanupComplete
                details.add("SAF app-UID provider: " + saf.detail)
                var remoteAccess: Boolean? = null
                var remoteUid: Int? = null
                when {
                    !SHIZUKU_MOVE_ENABLED.getBoolean() ->
                        details.add("Shizuku transfer is disabled")
                    !ShizukuFileAccess.isReadyForFileOps() ->
                        details.add(
                            "Shizuku unavailable: " +
                                ShizukuFileAccess.currentStatus().name +
                                "; no remote-UID access tested"
                        )
                    path == null ->
                        details.add(
                            "Provider/tree cannot safely map to an external-storage path; Shizuku path transfer unsupported"
                        )
                    else -> {
                        val backend = ShizukuTransferBackend(path)
                        val uid = transferResult { backend.remoteUid() }
                        remoteUid = uid.getOrNull()
                        val remote = probeBackend(backend, source)
                        remoteAccess = remote.accessed
                        cleanupComplete = cleanupComplete && remote.cleanupComplete
                        val identity =
                            when (remoteUid) {
                                0 -> "root UID 0"
                                2000 -> "shell UID 2000"
                                null -> "unknown remote UID"
                                else -> "remote UID " + remoteUid
                            }
                        details.add("Shizuku " + identity + ": " + remote.detail)
                    }
                }
                details.add(
                    "Access is destination/device-specific; Android/data access is not guaranteed"
                )
                if (!appAccess && remoteAccess != true)
                    throw IOException(details.joinToString(". "))
                DestinationProbe(
                    backend = if (remoteAccess == true) "Shizuku" else "SAF",
                    path = path,
                    detail = details.joinToString(". "),
                    providerAuthority = tree.authority,
                    appAccess = appAccess,
                    shizukuAccess = remoteAccess,
                    remoteUid = remoteUid,
                    cleanupComplete = cleanupComplete,
                )
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (source.exists() && !source.delete()) {
                        val cleanup =
                            IOException(
                                "Could not clean up owned local probe: ${source.absolutePath}"
                            )
                        val cancellation = failure as? CancellationException
                        if (cancellation != null) cancellation.addSuppressed(cleanup)
                        else throw cleanup
                    }
                }
            }
        }
    }

    private fun probeAttempt(factory: () -> TransferBackend): Pair<TransferBackend?, String?> =
        try {
            factory() to null
        } catch (error: Exception) {
            null to ("access failed: " + error.message)
        }

    private data class ProbeAttempt(
        val accessed: Boolean,
        val cleanupComplete: Boolean,
        val detail: String,
    )

    private suspend fun probeBackend(backend: TransferBackend, source: File): ProbeAttempt {
        var reservation: TransferReservation? = null
        var accessed = false
        var failure: Throwable? = null
        var cleanupFailure: Throwable? = null
        try {
            val owned = backend.reserve(".cat-probe-" + UUID.randomUUID() + ".tmp")
            reservation = owned
            val copied = backend.copy(source, owned) {}
            check(backend.verify(owned.stage, copied)) { "Probe stage did not verify" }
            backend.commit(owned, copied)
            check(backend.verify(owned.target, copied)) { "Probe destination did not verify" }
            accessed = true
        } catch (error: Throwable) {
            failure = error
        } finally {
            // A probe is never a user output. Cleanup both owned stage/target on cancellation.
            reservation?.let { owned ->
                withContext(NonCancellable + Dispatchers.IO) {
                    try {
                        backend.cleanup(owned, committed = false)
                    } catch (error: Throwable) {
                        cleanupFailure = error
                    }
                }
            }
        }
        val cancellation = failure as? CancellationException
        if (cancellation != null) {
            cleanupFailure?.let { cancellation.addSuppressed(it) }
            throw cancellation
        }
        val detail =
            buildList {
                    add(
                        if (accessed) "write/read succeeded"
                        else "access failed: " + failure?.message
                    )
                    if (cleanupFailure == null) add("owned probe cleanup complete")
                    else
                        add(
                            "CLEANUP FAILED for owned probe target ${reservation?.target}, stage ${reservation?.stage}: ${cleanupFailure?.message}"
                        )
                }
                .joinToString("; ")
        return ProbeAttempt(accessed, cleanupFailure == null, detail)
    }
}
