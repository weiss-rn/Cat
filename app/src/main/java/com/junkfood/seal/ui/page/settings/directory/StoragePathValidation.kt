package com.junkfood.seal.ui.page.settings.directory

import java.io.File

/** A direct yt-dlp output is always opened by the app UID, never by Shizuku. */
internal enum class PathCheck {
    Blank,
    Ok,
    BlockedRestricted,
    InvalidPath,
    NotWritable;

    val canCommit: Boolean
        get() = this == Blank || this == Ok
}

/** Segment-aware and traversal-normalized; similarly named ordinary folders are not restricted. */
internal fun isRestrictedPath(path: String): Boolean {
    val normalized = File(path.replace('\\', '/')).canonicalFile.path.replace('\\', '/')
    val segments = normalized.split('/').filter { it.isNotEmpty() }
    return segments.zipWithNext().any { (parent, child) ->
        parent.equals("Android", ignoreCase = true) &&
            (child.equals("data", ignoreCase = true) || child.equals("obb", ignoreCase = true))
    }
}

/**
 * Non-destructive preflight, not a promise that later writes cannot fail. Run on an IO dispatcher.
 */
internal fun checkDirectOutputPath(path: String): PathCheck {
    if (path.isBlank()) return PathCheck.Blank
    return try {
        if (path.any { it.code < 32 || it.code == 127 } || !File(path).isAbsolute) {
            return PathCheck.InvalidPath
        }
        // Canonical checks and the later raw -P write must describe the same route. Do not
        // accept traversal through an inaccessible parent just because its normalized target works.
        if (path.replace('\\', '/').split('/').any { it == "." || it == ".." }) {
            return PathCheck.InvalidPath
        }
        val destination = File(path).canonicalFile
        if (isRestrictedPath(destination.path)) return PathCheck.BlockedRestricted
        // An existing regular file must not be accepted just because its parent is writable.
        if (destination.exists() && !destination.isDirectory) return PathCheck.NotWritable
        var ancestor: File? = destination
        while (ancestor != null && !ancestor.exists()) ancestor = ancestor.parentFile
        if (ancestor != null && ancestor.isDirectory && ancestor.canWrite()) PathCheck.Ok
        else PathCheck.NotWritable
    } catch (_: Exception) {
        PathCheck.InvalidPath
    }
}

/** Main-thread-confined tickets prevent out-of-order IO completions, including A → B → A edits. */
internal class LatestPathValidation {
    data class Request internal constructor(val path: String, internal val revision: Long)

    private var revision = 0L

    fun begin(path: String): Request = Request(path, ++revision)

    fun invalidate() {
        revision++
    }

    fun isCurrent(request: Request): Boolean = request.revision == revision
}
