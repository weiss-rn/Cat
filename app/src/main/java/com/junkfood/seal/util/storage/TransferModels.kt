package com.junkfood.seal.util.storage

import java.io.IOException
import kotlinx.serialization.Serializable

@Serializable
data class TransferProgress(
    val completedFiles: Int = 0,
    val totalFiles: Int = 0,
    val bytesCopied: Long = 0,
    val totalBytes: Long = 0,
    val currentFile: String? = null,
    val backend: String = "",
) {
    val fraction: Float
        get() =
            if (totalBytes > 0) (bytesCopied.toDouble() / totalBytes).coerceIn(0.0, 1.0).toFloat()
            else if (totalFiles > 0) (completedFiles.toFloat() / totalFiles).coerceIn(0f, 1f)
            else 1f
}

@Serializable
data class DestinationProbe(
    val backend: String,
    val path: String? = null,
    val detail: String,
    val providerAuthority: String? = null,
    val appAccess: Boolean? = null,
    val shizukuAccess: Boolean? = null,
    val remoteUid: Int? = null,
    val cleanupComplete: Boolean = true,
)

/** Successful outputs are retained in the journal even when a later file fails. */
class PartialTransferException(
    val completedOutputs: List<String>,
    val pendingSources: List<String>,
    cause: Throwable,
) :
    IOException(
        "Transfer incomplete; " +
            pendingSources.size +
            " source(s) retained for retry: " +
            cause.message,
        cause,
    )

@Serializable data class TransferFingerprint(val bytes: Long, val sha256: String)

@Serializable
data class TransferReservation(
    val backend: String,
    val stage: String,
    val target: String,
    val ownership: String = "",
)

@Serializable
data class TransferEntry(
    val relativePath: String,
    val bytes: Long,
    val modified: Long,
    var sourceSha256: String? = null,
    var reservation: TransferReservation? = null,
    var fingerprint: TransferFingerprint? = null,
    var output: String? = null,
    var sourceDeleted: Boolean = false,
)

@Serializable
data class TransferJournal(
    val version: Int = 1,
    val destination: String,
    val entries: MutableList<TransferEntry> = mutableListOf(),
)
