package com.junkfood.seal.util.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * SAF uses a newly-created final document plus a unique stage; existing document IDs are never
 * opened for writing.
 */
class SafTransferBackend(private val context: Context, private val tree: Uri) : TransferBackend {
    override val name = "SAF"
    private val resolver = context.contentResolver
    private val treeId: String
    private val root: Uri

    init {
        require(
            tree.scheme == "content" &&
                !tree.authority.isNullOrBlank() &&
                DocumentsContract.isTreeUri(tree)
        ) {
            "Not a document-tree URI"
        }
        treeId = DocumentsContract.getTreeDocumentId(tree)
        require(treeId.isNotBlank()) { "Empty tree document ID" }
        root = DocumentsContract.buildDocumentUriUsingTree(tree, treeId)
    }

    private data class Child(val id: String, val name: String, val mime: String)

    override suspend fun reserve(relativePath: String): TransferReservation {
        TransferEngine.sourceFile(File("/cat-source"), relativePath)
        currentCoroutineContext().ensureActive()
        var parent = root
        val parts = relativePath.split('/')
        for (part in parts.dropLast(1)) {
            val children = children(parent)
            val existing = children.filter { it.name == part }
            check(existing.size <= 1) { "Ambiguous destination directory" }
            parent =
                if (existing.isEmpty())
                    createUnique(
                        parent,
                        part,
                        DocumentsContract.Document.MIME_TYPE_DIR,
                        children.map { it.id }.toSet(),
                    )
                else {
                    check(existing.single().mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        "Destination path component is a file"
                    }
                    DocumentsContract.buildDocumentUriUsingTree(tree, existing.single().id)
                }
        }
        val children = children(parent)
        val names = children.map { it.name }.toMutableSet()
        val ids = children.map { it.id }.toMutableSet()
        val baseName = parts.last()
        val requested =
            (0..1000).map { collisionName(baseName, it) }.firstOrNull { it !in names }
                ?: throw IOException("Cannot reserve destination name")
        val mime =
            MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(baseName.substringAfterLast('.', ""))
                ?: "application/octet-stream"
        val target = createUnique(parent, requested, mime, ids)
        ids.add(DocumentsContract.getDocumentId(target))
        var stage: Uri? = null
        try {
            check(documentSize(target) == 0L) { "New destination document is not empty" }
            val ownedStage =
                createUnique(
                    parent,
                    ".cat-stage-${UUID.randomUUID()}.tmp",
                    "application/octet-stream",
                    ids,
                )
            stage = ownedStage
            check(documentSize(ownedStage) == 0L) { "New staged document is not empty" }
            return TransferReservation(
                name,
                ownedStage.toString(),
                target.toString(),
                parent.toString(),
            )
        } catch (error: Throwable) {
            // The ID was distinct from all existing documents; deleting this owned reservation is
            // safe.
            stage?.let { owned ->
                try {
                    removeOwned(owned)
                } catch (cleanup: Throwable) {
                    error.addSuppressed(cleanup)
                }
            }
            try {
                removeOwned(target)
            } catch (cleanup: Throwable) {
                error.addSuppressed(cleanup)
            }
            throw error
        }
    }

    override suspend fun copy(
        source: File,
        reservation: TransferReservation,
        onBytes: (Long) -> Unit,
    ): TransferFingerprint {
        validateReservation(reservation)
        val stage = Uri.parse(reservation.stage)
        check(documentSize(stage) == 0L) { "Stage is not empty" }
        return source.inputStream().use { input ->
            copyVerifiedStreams(input, resolver.openOutputStream(stage, "w"), onBytes)
        }
    }

    override suspend fun verify(reference: String, fingerprint: TransferFingerprint): Boolean {
        val uri = validateUri(Uri.parse(reference))
        if (!exists(uri)) return false
        return com.junkfood.seal.util.storage.fingerprint(resolver.openInputStream(uri)) ==
            fingerprint
    }

    override suspend fun commit(
        reservation: TransferReservation,
        fingerprint: TransferFingerprint,
    ): String {
        validateReservation(reservation)
        val target = Uri.parse(reservation.target)
        check(documentSize(target) == 0L) { "Reserved target changed; refusing replacement" }
        val actual =
            resolver.openInputStream(Uri.parse(reservation.stage)).use { input ->
                copyVerifiedStreams(input, resolver.openOutputStream(target, "w"))
            }
        check(actual == fingerprint && verify(reservation.target, fingerprint)) {
            "SAF destination commit verification failed"
        }
        return reservation.target
    }

    override suspend fun cleanup(reservation: TransferReservation, committed: Boolean) {
        validateReservation(reservation)
        removeOwned(Uri.parse(reservation.stage))
        if (!committed) removeOwned(Uri.parse(reservation.target))
    }

    private fun children(parent: Uri): List<Child> {
        validateUri(parent)
        checkDirectory(parent)
        val childUri =
            DocumentsContract.buildChildDocumentsUriUsingTree(
                tree,
                DocumentsContract.getDocumentId(parent),
            )
        val projection =
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
        return resolver.query(childUri, projection, null, null, null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        Child(
                            cursor.getString(0) ?: throw IOException("Missing document ID"),
                            cursor.getString(1) ?: throw IOException("Missing document name"),
                            cursor.getString(2) ?: "",
                        )
                    )
                }
            }
        } ?: throw IOException("Provider returned a null child cursor")
    }

    private fun checkDirectory(uri: Uri) {
        val projection =
            arrayOf(
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_FLAGS,
            )
        resolver.query(uri, projection, null, null, null)?.use { cursor ->
            check(
                cursor.moveToFirst() &&
                    cursor.getString(0) == DocumentsContract.Document.MIME_TYPE_DIR
            ) {
                "Destination is not a directory"
            }
            check(cursor.getInt(1) and DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE != 0) {
                "Provider does not support creating documents"
            }
        } ?: throw IOException("Provider returned a null directory cursor")
    }

    private fun createUnique(
        parent: Uri,
        displayName: String,
        mime: String,
        existingIds: Set<String>,
    ): Uri {
        val created =
            DocumentsContract.createDocument(resolver, parent, mime, displayName)
                ?: throw IOException("Provider returned a null created document")
        // Never clean up/open a provider-returned preexisting ID, even on a provider bug.
        require(created.scheme == "content" && created.authority == tree.authority) {
            "Provider returned a foreign document"
        }
        val id = DocumentsContract.getDocumentId(created)
        check(id !in existingIds && id != treeId && id != DocumentsContract.getDocumentId(parent)) {
            "Provider returned an existing document instead of an exclusive reservation"
        }
        return validateUri(DocumentsContract.buildDocumentUriUsingTree(tree, id))
    }

    private fun documentSize(uri: Uri): Long {
        validateUri(uri)
        return resolver
            .query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)
            ?.use { cursor ->
                check(cursor.moveToFirst() && !cursor.isNull(0)) {
                    "Provider did not report destination size"
                }
                cursor.getLong(0)
            } ?: throw IOException("Provider returned a null document cursor")
    }

    private fun exists(uri: Uri): Boolean =
        try {
            resolver
                .query(
                    uri,
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                    null,
                    null,
                    null,
                )
                ?.use { it.moveToFirst() }
                ?: throw IOException("Provider returned a null document cursor")
        } catch (_: FileNotFoundException) {
            false
        }

    private fun removeOwned(uri: Uri) {
        validateUri(uri)
        if (exists(uri))
            check(DocumentsContract.deleteDocument(resolver, uri)) {
                "Cannot remove owned document"
            }
        check(!exists(uri)) { "Provider did not delete owned document" }
    }

    private fun validateReservation(reservation: TransferReservation) {
        require(reservation.backend == name && reservation.stage != reservation.target)
        val parent = validateUri(Uri.parse(reservation.ownership))
        val target = validateUri(Uri.parse(reservation.target))
        val stage = validateUri(Uri.parse(reservation.stage))
        // Check direct children too: a forged journal cannot authorize deletion elsewhere in the
        // tree.
        val children = children(parent).map { it.id }.toSet()
        val targetId = DocumentsContract.getDocumentId(target)
        val stageId = DocumentsContract.getDocumentId(stage)
        if (exists(target)) require(targetId in children) { "Target escaped reserved parent" }
        if (exists(stage)) require(stageId in children) { "Stage escaped reserved parent" }
    }

    private fun validateUri(uri: Uri): Uri {
        require(
            uri.scheme == "content" &&
                uri.authority == tree.authority &&
                DocumentsContract.isTreeUri(uri) &&
                DocumentsContract.getTreeDocumentId(uri) == treeId
        ) {
            "Document escaped selected provider/tree"
        }
        val id = DocumentsContract.getDocumentId(uri)
        if (id != treeId && exists(uri)) {
            // Fail closed when a provider cannot establish ancestry. URI syntax is not proof of
            // containment.
            require(DocumentsContract.isChildDocument(resolver, root, uri)) {
                "Provider cannot confirm document containment"
            }
        }
        return uri
    }
}
