package com.junkfood.seal.util.storage

import com.junkfood.seal.util.ShizukuFileAccess
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Portable no-replace protocol: exclusive empty target + private stage + owned-fd commit. Unlike
 * rename-over-placeholder, another transfer cannot win a collision and be overwritten. Final
 * placeholders/partial commit bytes may be visible until verification completes (SAF/FAT do not
 * provide a portable atomic no-replace rename). A failed commit never deletes its source.
 */
class ShizukuTransferBackend(private val root: String) : TransferBackend {
    override val name = "Shizuku"

    init {
        ShizukuFileAccess.volumeRoot(root)
    }

    override suspend fun reserve(relativePath: String): TransferReservation {
        TransferEngine.sourceFile(File("/cat-source"), relativePath)
        val parentRelative = relativePath.substringBeforeLast('/', "")
        val directory = if (parentRelative.isEmpty()) root else "$root/$parentRelative"
        val baseName = relativePath.substringAfterLast('/')
        ShizukuFileAccess.shell(
            ShizukuFileAccess.containment(root, root) +
                ShizukuFileAccess.safeDirectories(root, directory)
        )
        for (index in 0..1000) {
            val target = "$directory/${collisionName(baseName, index)}"
            val stage = "$directory/.cat-stage-${UUID.randomUUID()}.tmp"
            val quote = ShizukuFileAccess::shellEscape
            val result =
                ShizukuFileAccess.shell(
                        ShizukuFileAccess.containment(root, directory) +
                            "if (set -C; : > ${quote(target)}) 2>/dev/null; then " +
                            "if (set -C; : > ${quote(stage)}) 2>/dev/null; then " +
                            "stat -c '%d:%i' -- ${quote(target)} ${quote(stage)}; " +
                            "else rm -f -- ${quote(target)}; exit 74; fi; else echo collision; fi"
                    )
                    .stdout
            if (result.trim() == "collision") continue
            val identities = result.lines()
            check(identities.size == 2 && identities.all { it.matches(Regex("[0-9]+:[0-9]+")) }) {
                "Could not identify exclusive destination reservation"
            }
            return TransferReservation(name, stage, target, identities.joinToString("|"))
        }
        throw IOException("Cannot reserve a non-colliding destination name")
    }

    override suspend fun copy(
        source: File,
        reservation: TransferReservation,
        onBytes: (Long) -> Unit,
    ): TransferFingerprint {
        // exec replaces the tracked remote process: destroy() kills the copier itself,
        // not merely a parent shell while a detached cat keeps writing the destination.
        val command =
            ownedEmptyFd(reservation.stage, identities(reservation).second) + "exec cat >&3"
        val copied =
            ShizukuFileAccess.shell(command, source, onBytes).copied
                ?: throw IOException("Source stream was not copied")
        ShizukuFileAccess.shell("exec sync")
        return copied
    }

    override suspend fun verify(reference: String, fingerprint: TransferFingerprint): Boolean {
        validateReference(reference)
        val quote = ShizukuFileAccess.shellEscape(reference)
        val result =
            ShizukuFileAccess.shell(
                    ShizukuFileAccess.containment(root, File(reference).parent!!) +
                        "if [ -f $quote ] && [ ! -L $quote ]; then sha256sum -- $quote || exit 76; stat -c '%s' -- $quote || exit 76; else echo missing; fi"
                )
                .stdout
                .lines()
        if (result.size != 2) return false
        return result[0].substringBefore(' ').equals(fingerprint.sha256, ignoreCase = true) &&
            result[1].toLongOrNull() == fingerprint.bytes
    }

    override suspend fun commit(
        reservation: TransferReservation,
        fingerprint: TransferFingerprint,
    ): String {
        validateReference(reservation.stage)
        val quote = ShizukuFileAccess.shellEscape(reservation.stage)
        ShizukuFileAccess.shell(
            ownedEmptyFd(reservation.target, identities(reservation).first) +
                "[ ! -L $quote ] && [ \"$(stat -c '%d:%i' -- $quote)\" = ${ShizukuFileAccess.shellEscape(identities(reservation).second)} ] || exit 77; " +
                "exec cat -- $quote >&3"
        )
        ShizukuFileAccess.shell("exec sync")
        check(verify(reservation.target, fingerprint)) { "Destination commit verification failed" }
        return reservation.target
    }

    override suspend fun cleanup(reservation: TransferReservation, committed: Boolean) {
        val (targetIdentity, stageIdentity) = identities(reservation)
        removeOwned(reservation.stage, stageIdentity)
        if (!committed) removeOwned(reservation.target, targetIdentity)
    }

    suspend fun remoteUid(): Int? = ShizukuFileAccess.shell("id -u").stdout.trim().toIntOrNull()

    private fun ownedEmptyFd(path: String, identity: String): String {
        validateReference(path)
        val quote = ShizukuFileAccess.shellEscape(path)
        return ShizukuFileAccess.containment(root, File(path).parent!!) +
            "[ -f $quote ] && [ ! -L $quote ] || exit 77; exec 3>> $quote || exit 75; " +
            "[ \"$(stat -L -c '%d:%i' /proc/self/fd/3)\" = ${ShizukuFileAccess.shellEscape(identity)} ] && " +
            "[ \"$(stat -L -c '%s' /proc/self/fd/3)\" = 0 ] || exit 77; "
    }

    private suspend fun removeOwned(path: String, identity: String) {
        validateReference(path)
        val quote = ShizukuFileAccess.shellEscape(path)
        ShizukuFileAccess.shell(
            ShizukuFileAccess.containment(root, File(path).parent!!) +
                "if [ -e $quote ] || [ -L $quote ]; then " +
                "[ ! -L $quote ] && [ \"$(stat -c '%d:%i' -- $quote)\" = ${ShizukuFileAccess.shellEscape(identity)} ] || exit 77; " +
                "rm -- $quote || exit 78; fi; [ ! -e $quote ] && [ ! -L $quote ] || exit 78"
        )
    }

    private fun identities(reservation: TransferReservation): Pair<String, String> {
        require(reservation.backend == name)
        val values = reservation.ownership.split('|')
        require(values.size == 2 && values.all { it.matches(Regex("[0-9]+:[0-9]+")) }) {
            "Invalid reservation identity"
        }
        validateReference(reservation.target)
        validateReference(reservation.stage)
        require(
            File(reservation.target).parent == File(reservation.stage).parent &&
                File(reservation.stage).name.startsWith(".cat-stage-")
        ) {
            "Invalid staged reservation"
        }
        return values[0] to values[1]
    }

    private fun validateReference(reference: String) {
        require(
            reference.startsWith("$root/") &&
                !reference.contains('\\') &&
                reference.split('/').none { it == ".." || it == "." }
        ) {
            "Reservation escaped selected tree"
        }
        ShizukuFileAccess.shellEscape(reference)
    }
}
