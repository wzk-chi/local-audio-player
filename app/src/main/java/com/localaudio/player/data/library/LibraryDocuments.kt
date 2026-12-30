package com.localaudio.player.data.library

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import com.localaudio.player.data.model.AudioItem
import com.localaudio.player.data.model.FolderLocation

/** SAF operations. Only a library root needs conversion from a tree URI to a document URI. */
internal class LibraryDocuments(private val resolver: ContentResolver) {
    fun rootName(tree: Uri): String? =
        displayName(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)))

    fun renameAudio(item: AudioItem, name: String): AudioItem? {
        val original = displayName(item.uri) ?: return null
        val extension = original.substringAfterLast('.', "").takeIf { original.lastIndexOf('.') > 0 }
        val fileName = if (extension.isNullOrBlank() || name.endsWith(".$extension", ignoreCase = true)) {
            name
        } else {
            "$name.$extension"
        }
        val uri = rename(item.uri, fileName) ?: return null
        return item.copy(uri = uri, title = fileName.substringBeforeLast('.'))
    }

    fun rename(uri: Uri, name: String): Uri? =
        runCatching { DocumentsContract.renameDocument(resolver, uri, name) }.getOrNull()

    fun delete(uri: Uri): Boolean =
        runCatching { DocumentsContract.deleteDocument(resolver, uri) }.getOrDefault(false)

    private fun displayName(documentUri: Uri): String? = runCatching {
        resolver.query(
            documentUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()

    fun resolveDirectoryUri(location: FolderLocation): Uri? = runCatching {
        val root = Uri.parse(location.folderUri)
        var documentId = DocumentsContract.getTreeDocumentId(root)
        if (location.relativePath.isNotEmpty()) {
            location.relativePath.split('/').forEach { segment ->
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(root, documentId)
                documentId = resolver.query(
                    children,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                    ),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    val idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    var found: String? = null
                    while (cursor.moveToNext()) {
                        if (cursor.getString(nameColumn) == segment &&
                            cursor.getString(mimeColumn) == DocumentsContract.Document.MIME_TYPE_DIR
                        ) {
                            found = cursor.getString(idColumn)
                            break
                        }
                    }
                    found
                } ?: return@runCatching null
            }
        }
        DocumentsContract.buildDocumentUriUsingTree(root, documentId)
    }.getOrNull()
}
