package com.junkfood.seal.util.storage

/** Android-free validation of the ONLY provider convention safe to map to remote paths. */
data class ExternalStorageTree(val volume: String, val relativePath: String)

fun parseExternalStorageTree(
    scheme: String?,
    authority: String?,
    isTree: Boolean,
    treeId: String,
): ExternalStorageTree? {
    if (scheme != "content" || authority != "com.android.externalstorage.documents" || !isTree)
        return null
    val parts = treeId.split(":", limit = 2)
    if (parts.size != 2) return null
    val volume = parts[0]
    if (volume != "primary" && !volume.matches(Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}"))) return null
    val relative = parts[1]
    if (
        relative.startsWith('/') ||
            relative.contains('\\') ||
            relative.any { it.code < 32 || it.code == 127 }
    )
        return null
    if (
        relative.isNotEmpty() && relative.split('/').any { it.isEmpty() || it == "." || it == ".." }
    )
        return null
    return ExternalStorageTree(volume, relative)
}

fun collisionName(baseName: String, index: Int): String {
    require(
        baseName.isNotBlank() &&
            !baseName.contains('/') &&
            !baseName.contains('\\') &&
            baseName.none { it.code < 32 || it.code == 127 }
    ) {
        "Unsafe destination name"
    }
    if (index == 0) return baseName
    val dot = baseName.lastIndexOf('.')
    return if (dot > 0) "${baseName.substring(0, dot)} ($index)${baseName.substring(dot)}"
    else "$baseName ($index)"
}
