package com.junkfood.seal.util

import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.util.Log
import com.junkfood.seal.App
import com.junkfood.seal.util.storage.*
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku

/**
 * Opt-in Shizuku-backed file operations. Shizuku does NOT grant this app's process shell privileges
 * — every operation is executed as a remote `sh -c` process running with shell (ADB) UID, so only
 * string-safe paths may ever reach [shellEscape].
 *
 * Scope is deliberately narrow (move/mkdir/exists/delete): downloads still run through yt-dlp
 * exactly as before. When the user's destination is a non-primary volume (OTG/SD card) or a
 * restricted path (e.g. another app's `Android/data`), yt-dlp writes to the app temp dir first and
 * the results are moved into place from here, replacing the slow SAF stream-copy path.
 */
object ShizukuFileAccess {

    private const val TAG = "ShizukuFileAccess"
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private const val REQUEST_CODE = 4201

    /** Per-command ceiling allows verified multi-GB copies to slow OTG media. */
    private const val COMMAND_TIMEOUT_MINUTES = 30L

    private val execMutex = Mutex()

    enum class ShizukuStatus {
        NOT_INSTALLED,
        NOT_RUNNING,
        NO_PERMISSION,
        READY,
    }

    fun currentStatus(): ShizukuStatus {
        if (!isShizukuInstalled()) return ShizukuStatus.NOT_INSTALLED
        if (!isShizukuRunning()) return ShizukuStatus.NOT_RUNNING
        if (!hasPermission()) return ShizukuStatus.NO_PERMISSION
        return ShizukuStatus.READY
    }

    fun isShizukuInstalled(): Boolean =
        runCatching {
                App.context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
                true
            }
            .getOrDefault(false)

    fun isShizukuRunning(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun hasPermission(): Boolean =
        runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }
            .getOrDefault(false)

    /** Must be called from the main thread (the permission dialog is routed to the activity). */
    fun requestPermission() {
        runCatching { Shizuku.requestPermission(REQUEST_CODE) }
            .onFailure { Log.w(TAG, "requestPermission failed", it) }
    }

    fun addPermissionResultListener(listener: Shizuku.OnRequestPermissionResultListener) {
        runCatching { Shizuku.addRequestPermissionResultListener(listener) }
    }

    fun removePermissionResultListener(listener: Shizuku.OnRequestPermissionResultListener) {
        runCatching { Shizuku.removeRequestPermissionResultListener(listener) }
    }

    /** True when Shizuku can be used right now for the move fast-path. */
    fun isReadyForFileOps(): Boolean = isShizukuRunning() && hasPermission()

    /** Only the platform external-storage provider's validated volume/path convention is mapped. */
    fun resolveTreeUriRealPath(uri: Uri): String? =
        runCatching {
                val mapped =
                    parseExternalStorageTree(
                        uri.scheme,
                        uri.authority,
                        DocumentsContract.isTreeUri(uri),
                        DocumentsContract.getTreeDocumentId(uri),
                    ) ?: return@runCatching null
                val root =
                    if (mapped.volume == "primary")
                        Environment.getExternalStorageDirectory().canonicalFile
                    else File("/storage/" + mapped.volume).canonicalFile
                val relative = mapped.relativePath
                val target = File(root, relative).canonicalFile
                if (
                    target != root &&
                        !target.path.startsWith(
                            root.path.trimEnd(File.separatorChar) + File.separator
                        )
                )
                    return@runCatching null
                target.absolutePath
            }
            .getOrNull()

    suspend fun moveDirectoryContents(tempPath: File, destDirPath: String): Result<List<String>> =
        transferResult {
            withContext(Dispatchers.IO) {
                TransferEngine(
                        FileTransferJournalStore(
                            tempPath,
                            App.context.noBackupFilesDir,
                            AndroidJournalCheckpointOperations,
                        ),
                        listOf(ShizukuTransferBackend(destDirPath)),
                    )
                    .transfer(tempPath, destDirPath)
            }
        }

    /** Compatibility helper, also verified and no-overwrite. Private app sources use stdin. */
    suspend fun moveFile(sourcePath: String, targetPath: String): Result<Unit> = transferResult {
        withContext(Dispatchers.IO) {
            val source = File(sourcePath)
            val backend =
                ShizukuTransferBackend(
                    File(targetPath).parent ?: error("Missing destination parent")
                )
            val reservation = backend.reserve(File(targetPath).name)
            var committed = false
            try {
                val copied = backend.copy(source, reservation) {}
                check(backend.verify(reservation.stage, copied)) { "Stage verification failed" }
                backend.commit(reservation, copied)
                check(backend.verify(reservation.target, copied)) { "Commit verification failed" }
                check(fingerprint(source.inputStream()) == copied) {
                    "Source changed during transfer"
                }
                committed = true
                check(source.delete()) { "Verified source could not be deleted" }
            } finally {
                // A cancellation leaves its owned reservation; never swallow cancellation.
                if (currentCoroutineContext().isActive) backend.cleanup(reservation, committed)
            }
        }
    }

    suspend fun checkMkdirs(dirPath: String): Result<Unit> = transferResult {
        val root = volumeRoot(dirPath)
        shell(containment(root, root) + safeDirectories(root, dirPath))
        Unit
    }

    suspend fun checkExists(path: String): Result<Boolean> = transferResult {
        val root = volumeRoot(path)
        shell(
                containment(root, File(path).parent ?: root) +
                    "if [ -e ${shellEscape(path)} ] || [ -L ${shellEscape(path)} ]; then echo y; else echo n; fi"
            )
            .stdout
            .trim() == "y"
    }

    suspend fun deletePath(path: String, recursive: Boolean = false): Result<Unit> =
        transferResult {
            val root = volumeRoot(path)
            require(File(path).absolutePath != root) { "Cannot remove a volume root" }
            shell(
                containment(root, File(path).parent ?: root) +
                    "rm ${if (recursive) "-r " else ""}-f -- ${shellEscape(path)}"
            )
            Unit
        }

    internal data class ShellResult(val stdout: String, val copied: TransferFingerprint? = null)

    /** Both pipes are drained concurrently and bounded; every remote resource has one owner. */
    internal suspend fun shell(
        command: String,
        source: File? = null,
        onBytes: (Long) -> Unit = {},
    ): ShellResult =
        execMutex.withLock {
            withContext(Dispatchers.IO) {
                check(isReadyForFileOps()) { "Shizuku is unavailable or permission was revoked" }
                val service = IShizukuService.Stub.asInterface(Shizuku.getBinder())
                val remote = service.newProcess(arrayOf("sh", "-c", command), null, null)
                val resources = mutableListOf<Closeable>()
                try {
                    val stdout =
                        ParcelFileDescriptor.AutoCloseInputStream(remote.getInputStream()).also {
                            resources.add(it)
                        }
                    val stderr =
                        ParcelFileDescriptor.AutoCloseInputStream(remote.getErrorStream()).also {
                            resources.add(it)
                        }
                    val stdin =
                        ParcelFileDescriptor.AutoCloseOutputStream(remote.getOutputStream()).also {
                            resources.add(it)
                        }
                    coroutineScope {
                        val out = async(Dispatchers.IO) { boundedText(stdout) }
                        val err = async(Dispatchers.IO) { boundedText(stderr) }
                        val writer =
                            async(Dispatchers.IO) {
                                if (source == null) {
                                    stdin.close()
                                    null
                                } else copyVerifiedStreams(source.inputStream(), stdin, onBytes)
                            }
                        try {
                            withTimeout(TimeUnit.MINUTES.toMillis(COMMAND_TIMEOUT_MINUTES)) {
                                while (
                                    !remote.waitForTimeout(200L, TimeUnit.MILLISECONDS.name)
                                ) currentCoroutineContext().ensureActive()
                                currentCoroutineContext().ensureActive()
                                val copied = writer.await()
                                val outText = out.await()
                                val errText = err.await()
                                val exit = remote.exitValue()
                                if (exit != 0)
                                    throw IOException(
                                        "Shizuku operation failed (exit $exit): ${errText.ifBlank { outText }.trim()}"
                                    )
                                ShellResult(outText.trimEnd('\n'), copied)
                            }
                        } finally {
                            // Destroy before coroutineScope waits for readers/writer: cancellation
                            // must
                            // break blocked pipes instead of waiting for a multi-GB copy to finish.
                            runCatching { remote.destroy() }
                            resources.forEach { runCatching { it.close() } }
                        }
                    }
                } finally {
                    runCatching { remote.destroy() }
                    resources.forEach { runCatching { it.close() } }
                }
            }
        }

    private suspend fun boundedText(stream: java.io.InputStream): String {
        val retained = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = stream.read(buffer)
            if (count < 0) break
            if (count > 0 && retained.size() < 65536)
                retained.write(buffer, 0, minOf(count, 65536 - retained.size()))
        }
        return retained.toString("UTF-8")
    }

    internal fun shellEscape(arg: String): String {
        require(arg.none { it.code < 32 || it.code == 127 }) {
            "Control characters are not allowed in remote paths"
        }
        return "'${arg.replace("'", "'\\''")}'"
    }

    internal fun volumeRoot(path: String): String {
        require(
            path.startsWith('/') &&
                !path.contains('\\') &&
                path.split('/').none { it == "." || it == ".." }
        ) {
            "Unsafe storage path"
        }
        val match =
            Regex("^(/storage/(?:[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}|emulated/[0-9]+))(?:/|$)").find(path)
                ?: throw IllegalArgumentException("Not a supported external-storage volume")
        return match.groupValues[1]
    }

    /** Revalidate canonical containment remotely, where mounted volume/symlink state is visible. */
    internal fun containment(root: String, parent: String): String {
        val volume = volumeRoot(root)
        require(parent == root || parent.startsWith(root.trimEnd('/') + "/")) {
            "Destination escaped selected tree"
        }
        return "v=$(realpath -- ${shellEscape(volume)}) || exit 71; " +
            "r=$(realpath -- ${shellEscape(root)}) || exit 71; case \"\$r/\" in \"\$v/\"*) ;; *) exit 72;; esac; " +
            "p=$(realpath -- ${shellEscape(parent)}) || exit 71; case \"\$p/\" in \"\$r/\"*) ;; *) exit 72;; esac; "
    }

    /**
     * Create nested directories one component at a time; never mkdir through an escaped symlink.
     */
    internal fun safeDirectories(root: String, target: String): String {
        require(target == root || target.startsWith(root.trimEnd('/') + "/")) {
            "Destination escaped tree"
        }
        val relative = File(target).relativeTo(File(root)).invariantSeparatorsPath
        var parent = root
        return relative
            .split('/')
            .filter { it.isNotEmpty() && it != "." }
            .joinToString("") { component ->
                require(component != "..")
                val next = "$parent/$component"
                val operation =
                    containment(root, parent) +
                        "[ ! -L ${shellEscape(next)} ] || exit 72; if [ ! -d ${shellEscape(next)} ]; then mkdir -- ${shellEscape(next)} || exit 73; fi; "
                parent = next
                operation
            }
    }
}

internal suspend fun <T> transferResult(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        Result.failure(error)
    }
