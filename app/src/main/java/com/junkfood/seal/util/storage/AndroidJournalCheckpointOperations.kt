package com.junkfood.seal.util.storage

import android.system.Os
import android.system.OsConstants
import java.io.File

/** API21+ directory fsync makes backup/publication ordering durable on Android filesystems. */
object AndroidJournalCheckpointOperations :
    JournalCheckpointOperations by DefaultJournalCheckpointOperations {
    override fun syncDirectory(directory: File) {
        val descriptor = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
        try {
            check(OsConstants.S_ISDIR(Os.fstat(descriptor).st_mode)) {
                "Journal sync target is not a directory"
            }
            Os.fsync(descriptor)
        } finally {
            Os.close(descriptor)
        }
    }
}
