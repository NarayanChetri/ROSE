package dev.narayan.rose

import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MergeCursor
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * Handles access to `Android/data` and `Android/obb` without root/Shizuku,
 * and generalized access to other SAF Tree URIs (like Google Drive or SD Cards).
 */
object SafManager {

    private const val AUTHORITY = "com.android.externalstorage.documents"
    private const val DOC_ID_ROOT = "primary:"
    private const val DOC_ID_ANDROID = "primary:Android"
    private const val DOC_ID_ANDROID_DATA = "primary:Android/data"
    private const val DOC_ID_ANDROID_OBB = "primary:Android/obb"

    /** Tree Uri for the whole "This device" storage root - the single permission we request. */
    private val ROOT_TREE_URI: Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, DOC_ID_ROOT)

    /** Document Uri (not tree) for the root - used only as the picker's starting location. */
    private val ROOT_DOCUMENT_URI: Uri = DocumentsContract.buildDocumentUri(AUTHORITY, DOC_ID_ROOT)

    fun isSafUri(path: String): Boolean {
        val p = path.replace('\\', '/')
        // Only match genuine URI schemes; avoid false-positives on file paths
        // that happen to contain the substring "content:/" (e.g. a folder
        // literally named "content:"). Use startsWith only.
        return p.startsWith("content://") || p.startsWith("/content:/")
    }

    fun normalizeSafPath(path: String): String {
        val p = path.trim().replace('\\', '/')
        if (p.startsWith("/content:/")) {
            return "content://" + p.removePrefix("/content:/").removePrefix("/")
        }
        if (p.startsWith("content:/") && !p.startsWith("content://")) {
            return "content://" + p.removePrefix("content:/").removePrefix("/")
        }
        if (p.contains("content:/")) {
            val after = p.substringAfter("content:/").removePrefix("/")
            return "content://$after"
        }
        return p
    }

    fun isCloudUri(path: String): Boolean {
        val clean = path.replace('\\', '/')
        val lower = clean.lowercase().trim()
        val schemes = listOf("mega", "onedrive", "gdrive", "dropbox", "smb", "ftp", "ftps", "sftp", "webdav", "webdavs")
        if (schemes.any { lower.startsWith("$it://") || lower.startsWith("$it:/") }) {
            return true
        }
        if (!isSafUri(clean)) return false
        val normalized = normalizeSafPath(clean)
        val uri = try { Uri.parse(normalized) } catch (e: Exception) { null }
        val authority = uri?.authority ?: ""
        return authority.contains("docs", ignoreCase = true) ||
                authority.contains("cloud", ignoreCase = true) ||
                authority.contains("onedrive", ignoreCase = true) ||
                authority.contains("dropbox", ignoreCase = true) ||
                authority.contains("google", ignoreCase = true) ||
                authority.contains("drive", ignoreCase = true) ||
                (authority.isNotEmpty() &&
                        authority != "com.android.externalstorage.documents" &&
                        authority != "com.android.providers.media.documents" &&
                        authority != "com.android.providers.downloads.documents")
    }


    // ---------------------------------------------------------------------
    // Path classification
    // ---------------------------------------------------------------------

    private fun primaryStorage(): String = android.os.Environment.getExternalStorageDirectory().absolutePath

    /** True if [path] is inside Android/data or Android/obb on any storage volume. */
    fun isRestrictedPath(path: String): Boolean {
        if (isSafUri(path)) return true
        val lowPath = try { File(path).canonicalPath.lowercase() } catch (e: Exception) { path.lowercase() }

        // The app's own internal/external files directory (inside Android/data/dev.narayan.rose)
        // is never restricted to our own process!
        if (lowPath.contains("/android/data/dev.narayan.rose") || lowPath.contains("/android/obb/dev.narayan.rose")) {
            return false
        }

        // Check for Android/data or Android/obb at the end of path or as a directory segment
        return lowPath.endsWith("/android/data") || lowPath.contains("/android/data/") ||
                lowPath.endsWith("/android/obb") || lowPath.contains("/android/obb/")
    }

    fun normalizePath(path: String): String {
        if (isSafUri(path) || path.contains("://")) return path
        var p = path.replace(Regex("/+"), "/")
        val primary = primaryStorage()
        if (p.startsWith("/sdcard")) {
            p = p.replaceFirst("/sdcard", primary)
        } else if (p.startsWith("/mnt/sdcard")) {
            p = p.replaceFirst("/mnt/sdcard", primary)
        }
        return p
    }

    fun isSamePath(path1: String, path2: String): Boolean {
        val clean1 = normalizePath(path1).trimEnd('/')
        val clean2 = normalizePath(path2).trimEnd('/')
        if (clean1.equals(clean2, ignoreCase = true)) return true
        return try {
            if (!isSafUri(clean1) && !isSafUri(clean2)) {
                File(clean1).canonicalPath.equals(File(clean2).canonicalPath, ignoreCase = true)
            } else false
        } catch (e: Exception) {
            false
        }
    }

    fun isSubdirectoryOrSame(childPath: String, parentPath: String): Boolean {
        val cleanChild = normalizePath(childPath).trimEnd('/')
        val cleanParent = normalizePath(parentPath).trimEnd('/')
        if (isSamePath(cleanChild, cleanParent)) return true

        val pWithSlash = "$cleanParent/"
        if (cleanChild.startsWith(pWithSlash, ignoreCase = true)) return true

        return try {
            if (!isSafUri(cleanChild) && !isSafUri(cleanParent)) {
                val child = File(cleanChild).canonicalFile
                val parent = File(cleanParent).canonicalFile
                child == parent || child.canonicalPath.startsWith(parent.canonicalPath + File.separator)
            } else false
        } catch (e: Exception) {
            false
        }
    }

    /** Splits a restricted [path] into (documentId of Android/data or Android/obb, relative path beyond it). */
    private fun splitAndroidSubRoot(path: String): Pair<String, String>? {
        val norm = normalizePath(path)
        val primary = primaryStorage()
        val dataRoot = "$primary/Android/data"
        val obbRoot = "$primary/Android/obb"
        val (docId, root) = when {
            norm == dataRoot || norm.startsWith("$dataRoot/") -> DOC_ID_ANDROID_DATA to dataRoot
            norm == obbRoot || norm.startsWith("$obbRoot/") -> DOC_ID_ANDROID_OBB to obbRoot
            else -> return null
        }
        return docId to norm.removePrefix(root).removePrefix("/")
    }

    private fun documentIdForPath(path: String): String? {
        val (rootDocId, relative) = splitAndroidSubRoot(path) ?: return null
        return if (relative.isEmpty()) rootDocId else "$rootDocId/$relative"
    }

    private fun treeMatches(treeId: String, fullDocId: String): Boolean {
        if (fullDocId == treeId) return true
        if (treeId.endsWith(":")) return fullDocId.startsWith(treeId)
        return fullDocId.startsWith("$treeId/")
    }

    // ---------------------------------------------------------------------
    // Permission - ONE root grant covers both Android/data and Android/obb
    // ---------------------------------------------------------------------

    private fun persistedRootTreeUri(context: Context): Uri? {
        val rootUriString = ROOT_TREE_URI.toString()
        return context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .map { it.uri }
            .find { it.toString() == rootUriString }
    }

    fun hasRootPermission(context: Context): Boolean = persistedRootTreeUri(context) != null

    fun hasPermission(context: Context, path: String): Boolean {
        if (isSafUri(path)) return true 
        if (!isRestrictedPath(path)) return true
        if (hasRootPermission(context)) return true
        
        // Check if we have a persisted permission for this specific folder or a parent
        val docId = documentIdForPath(path) ?: return false
        return context.contentResolver.persistedUriPermissions.any { 
            it.isReadPermission && it.uri.toString().contains(docId.replace(":", "%3A"))
        }
    }

    /** One-time root grant request - points the system picker straight at the storage root. */
    fun requestRootPermission(): Intent {
        return Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            putExtra("android.provider.extra.INITIAL_URI", ROOT_DOCUMENT_URI)
            putExtra("android.provider.extra.SHOW_ADVANCED", true)
        }
    }

    /** Kept for call-site compatibility - path is only used to confirm it's actually restricted. */
    fun requestPermission(context: Context, path: String): Intent? {
        if (isSafUri(path)) return null
        if (!isRestrictedPath(path)) return null
        
        // Targeted permission request for specific subfolder (like CX/NFile)
        val docId = documentIdForPath(path) ?: return requestRootPermission()
        val initialUri = DocumentsContract.buildDocumentUri(AUTHORITY, docId)
        
        return Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            putExtra("android.provider.extra.INITIAL_URI", initialUri)
            putExtra("android.provider.extra.SHOW_ADVANCED", true)
        }
    }

    // ---------------------------------------------------------------------
    // DocumentFile resolution (core of every operation below)
    // ---------------------------------------------------------------------

    fun getDocumentFile(context: Context, path: String): DocumentFile? {
        if (isSafUri(path)) {
            val parsedUri = Uri.parse(normalizeSafPath(path))
            return try {
                if (DocumentsContract.isDocumentUri(context, parsedUri)) {
                    DocumentFile.fromSingleUri(context, parsedUri)
                } else {
                    DocumentFile.fromTreeUri(context, parsedUri) ?: DocumentFile.fromSingleUri(context, parsedUri)
                }
            } catch (e: Exception) {
                try {
                    DocumentFile.fromSingleUri(context, parsedUri)
                } catch (e2: Exception) {
                    null
                }
            }
        }
        
        val (rootDocId, relativePath) = splitAndroidSubRoot(path) ?: return null
        val fullDocId = if (relativePath.isEmpty()) rootDocId else "$rootDocId/$relativePath"
        
        // Try to find a persisted URI that can reach this path
        val treeUri = context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .map { it.uri }
            .find { uri -> 
                val treeId = try { DocumentsContract.getTreeDocumentId(uri) } catch (e: Exception) { null }
                treeId != null && treeMatches(treeId, fullDocId)
            } ?: return null

        var doc = DocumentFile.fromSingleUri(
            context, DocumentsContract.buildDocumentUriUsingTree(treeUri, fullDocId)
        )
        
        if (doc == null || !doc.exists()) {
            // Fallback: start from tree root and walk down
            val treeId = DocumentsContract.getTreeDocumentId(treeUri)
            doc = DocumentFile.fromSingleUri(context, DocumentsContract.buildDocumentUriUsingTree(treeUri, treeId))
            if (doc == null) return null
            
            val relativeToTree = fullDocId.removePrefix(treeId).removePrefix("/")
            if (relativeToTree.isEmpty()) return doc
            
            for (part in relativeToTree.split("/").filter { it.isNotEmpty() }) {
                doc = doc!!.findFile(part) ?: return null
            }
        }

        return doc
    }

    private fun getOrCreateParentDocumentFile(context: Context, path: String): DocumentFile? {
        val parentPath = path.substringBeforeLast("/", "")
        if (parentPath.isEmpty()) return null
        return getDocumentFile(context, parentPath)
    }

    fun exists(context: Context, path: String): Boolean {
        if (isSafUri(path)) {
            return try {
                val parsedUri = Uri.parse(normalizeSafPath(path))
                val doc = if (DocumentsContract.isDocumentUri(context, parsedUri)) {
                    DocumentFile.fromSingleUri(context, parsedUri)
                } else {
                    DocumentFile.fromTreeUri(context, parsedUri) ?: DocumentFile.fromSingleUri(context, parsedUri)
                }
                doc?.exists() == true
            } catch (e: Exception) {
                false
            }
        }
        val doc = getDocumentFile(context, path)
        return doc != null && doc.exists()
    }

    fun isDirectory(context: Context, path: String): Boolean {
        if (isSafUri(path)) {
            val parsedUri = Uri.parse(normalizeSafPath(path))
            return try {
                if (DocumentsContract.isDocumentUri(context, parsedUri)) {
                    val doc = DocumentFile.fromSingleUri(context, parsedUri)
                    doc?.isDirectory == true
                } else {
                    val doc = DocumentFile.fromTreeUri(context, parsedUri)
                    doc?.isDirectory == true || DocumentsContract.isTreeUri(parsedUri)
                }
            } catch (e: Exception) {
                false
            }
        }
        return getDocumentFile(context, path)?.isDirectory == true
    }

    /** Content Uri for a path, suitable for ACTION_VIEW / ACTION_SEND with FLAG_GRANT_READ_URI_PERMISSION. */
    fun getContentUri(context: Context, path: String): Uri? {
        if (isSafUri(path)) {
            return Uri.parse(normalizeSafPath(path))
        }
        val doc = getDocumentFile(context, path)
        if (doc != null) return doc.uri
        val (rootDocId, relativePath) = splitAndroidSubRoot(path) ?: return null
        val fullDocId = if (relativePath.isEmpty()) rootDocId else "$rootDocId/$relativePath"
        val treeUri = context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .map { it.uri }
            .find { uri -> 
                val treeId = try { DocumentsContract.getTreeDocumentId(uri) } catch (e: Exception) { null }
                treeId != null && treeMatches(treeId, fullDocId)
            } ?: return null
        return DocumentsContract.buildDocumentUriUsingTree(treeUri, fullDocId)
    }

    // ---------------------------------------------------------------------
    // Listing
    // ---------------------------------------------------------------------

    fun listFiles(context: Context, path: String): List<FileItem> {
        if (isSafUri(path)) {
            return listFilesByUri(context, Uri.parse(normalizeSafPath(path)))
        }

        val treeUri = persistedRootTreeUri(context) ?: return emptyList()
        val documentId = documentIdForPath(path) ?: return emptyList()

        return try {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
            val rawCursor = context.contentResolver.query(childrenUri, null, null, null, null)
                ?: return emptyList()

            val cursor = if (documentId == DOC_ID_ANDROID) {
                mergeHiddenAndroidChildren(context, treeUri, rawCursor)
            } else {
                rawCursor
            }

            val results = mutableListOf<FileItem>()
            cursor.use { c ->
                val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val lastModIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)

                while (c.moveToNext()) {
                    val name = c.getString(nameIdx) ?: continue
                    val isDir = c.getString(mimeIdx) == DocumentsContract.Document.MIME_TYPE_DIR
                    val mime = c.getString(mimeIdx)
                    val id = c.getString(idIdx)

                    val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)

                    results.add(
                        FileItem(
                            file = File(childUri.toString()),
                            isDirectory = isDir,
                            name = name,
                            size = c.getLong(sizeIdx),
                            lastModified = c.getLong(lastModIdx),
                            extension = name.substringAfterLast('.', "").lowercase(),
                            mimeType = mime
                        )
                    )
                }
            }
            results
        } catch (e: Exception) {
            // Fallback to DocumentFile traversal if the direct cursor query fails
            try {
                val document = getDocumentFile(context, path) ?: return emptyList()
                document.listFiles().map { doc ->
                    val name = doc.name ?: ""
                    FileItem(
                        file = File(doc.uri.toString()),
                        isDirectory = doc.isDirectory,
                        name = name,
                        size = doc.length(),
                        lastModified = doc.lastModified(),
                        extension = name.substringAfterLast('.', "").lowercase(),
                        mimeType = doc.type
                    )
                }
            } catch (e2: Exception) {
                emptyList()
            }
        }
    }

    fun listFilesByUri(context: Context, uri: Uri): List<FileItem> {
        val results = mutableListOf<FileItem>()
        val authority = uri.authority ?: return emptyList()

        val treeId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (e: Exception) {
            null
        }

        val documentId = try {
            DocumentsContract.getDocumentId(uri)
        } catch (e: Exception) {
            treeId
        }

        val effectiveTreeId = treeId ?: documentId
        val effectiveDocId = documentId ?: treeId

        if (effectiveTreeId != null && effectiveDocId != null) {
            try {
                val treeUri = DocumentsContract.buildTreeDocumentUri(authority, effectiveTreeId)
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, effectiveDocId)

                context.contentResolver.query(childrenUri, null, null, null, null)?.use { c ->
                    val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val lastModIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)

                    while (c.moveToNext()) {
                        val name = if (nameIdx >= 0 && !c.isNull(nameIdx)) c.getString(nameIdx) else null
                        if (name.isNullOrEmpty()) continue
                        val mime = if (mimeIdx >= 0 && !c.isNull(mimeIdx)) c.getString(mimeIdx) else null
                        val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                        val id = if (idIdx >= 0 && !c.isNull(idIdx)) c.getString(idIdx) else null ?: continue

                        // Always build using the treeUri to maintain access permissions
                        val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                        val size = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else 0L
                        val lastMod = if (lastModIdx >= 0 && !c.isNull(lastModIdx)) c.getLong(lastModIdx) else 0L

                        results.add(
                            FileItem(
                                file = File(childUri.toString()),
                                isDirectory = isDir,
                                name = name,
                                size = size,
                                lastModified = lastMod,
                                extension = name.substringAfterLast('.', "").lowercase(),
                                mimeType = mime
                            )
                        )
                    }
                }
            } catch (e: Exception) {}
        }

        if (results.isEmpty()) {
            try {
                val doc = if (DocumentsContract.isTreeUri(uri)) {
                    DocumentFile.fromTreeUri(context, uri)
                } else if (effectiveTreeId != null && effectiveDocId != null) {
                    val treeUri = DocumentsContract.buildTreeDocumentUri(authority, effectiveTreeId)
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, effectiveDocId)
                    DocumentFile.fromTreeUri(context, docUri) ?: DocumentFile.fromSingleUri(context, docUri)
                } else {
                    DocumentFile.fromTreeUri(context, uri)
                }
                if (doc != null && doc.isDirectory) {
                    doc.listFiles().forEach { child ->
                        val name = child.name ?: ""
                        if (name.isNotEmpty()) {
                            results.add(
                                FileItem(
                                    file = File(child.uri.toString()),
                                    isDirectory = child.isDirectory,
                                    name = name,
                                    size = child.length(),
                                    lastModified = child.lastModified(),
                                    extension = name.substringAfterLast('.', "").lowercase(),
                                    mimeType = child.type
                                )
                            )
                        }
                    }
                }
            } catch (e: Exception) {}
        }

        return results
    }

    /**
     * Android's ExternalStorageProvider hides Android/data and Android/obb from the
     * normal children query of Android/ - re-query them directly by document ID and
     * merge them back in. This is the same hack Material Files ships
     * (ExternalStorageProviderHacks.kt).
     */
    private fun mergeHiddenAndroidChildren(context: Context, treeUri: Uri, cursor: Cursor): Cursor {
        var hasData = false
        var hasObb = false
        val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        while (cursor.moveToNext()) {
            when (cursor.getString(idIdx)) {
                DOC_ID_ANDROID_DATA -> hasData = true
                DOC_ID_ANDROID_OBB -> hasObb = true
            }
        }
        cursor.moveToPosition(-1)

        if (hasData && hasObb) return cursor

        val cursors = mutableListOf(cursor)
        if (!hasData) {
            context.contentResolver.query(
                DocumentsContract.buildDocumentUriUsingTree(treeUri, DOC_ID_ANDROID_DATA), null, null, null, null
            )?.let { cursors += it }
        }
        if (!hasObb) {
            context.contentResolver.query(
                DocumentsContract.buildDocumentUriUsingTree(treeUri, DOC_ID_ANDROID_OBB), null, null, null, null
            )?.let { cursors += it }
        }
        return MergeCursor(cursors.toTypedArray())
    }

    fun listChildPaths(context: Context, path: String): List<String> {
        return listFiles(context, path).map { it.file.path }
    }

    // ---------------------------------------------------------------------
    // Create / Delete / Rename
    // ---------------------------------------------------------------------

    fun createDirectory(context: Context, path: String): Boolean {
        val normPath = normalizeSafPath(path)
        if (exists(context, normPath)) return isDirectory(context, normPath)
        val parentPath = normPath.substringBeforeLast("/")
        val dirName = normPath.substringAfterLast("/")
        var parentDoc = getDocumentFile(context, parentPath)
        if (parentDoc == null || !parentDoc.exists()) {
            createDirectory(context, parentPath)
            parentDoc = getDocumentFile(context, parentPath)
        }
        val parentUri = if (isSafUri(parentPath)) Uri.parse(parentPath) else parentDoc?.uri
        if (parentDoc == null && parentUri == null) return false
        return try {
            if (parentDoc != null && parentDoc.uri.authority == AUTHORITY) {
                DocumentsContract.createDocument(context.contentResolver, parentDoc.uri, DocumentsContract.Document.MIME_TYPE_DIR, dirName) != null
            } else {
                val pUri = parentDoc?.uri ?: parentUri!!
                DocumentsContract.createDocument(context.contentResolver, pUri, DocumentsContract.Document.MIME_TYPE_DIR, dirName) != null
                    || (parentDoc?.createDirectory(dirName) != null)
            }
        } catch (e: Exception) {
            try {
                val pUri = parentDoc?.uri ?: parentUri
                if (pUri != null) {
                    val authority = pUri.authority
                    val docId = try { DocumentsContract.getDocumentId(pUri) } catch (ex: Exception) { null }
                    if (authority != null && docId != null) {
                        val directUri = DocumentsContract.buildDocumentUri(authority, docId)
                        DocumentsContract.createDocument(context.contentResolver, directUri, DocumentsContract.Document.MIME_TYPE_DIR, dirName) != null
                    } else false
                } else false
            } catch (e2: Exception) {
                false
            }
        }
    }

    fun createFileDocument(context: Context, path: String, mimeType: String? = null): DocumentFile? {
        val normPath = normalizeSafPath(path)
        val fileName = normPath.substringAfterLast("/")
        val extension = fileName.substringAfterLast(".", "")

        val resolvedMimeType = mimeType ?: if (extension.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.lowercase())
        } else {
            null
        } ?: "application/octet-stream"

        val parentPath = normPath.substringBeforeLast("/", "")
        if (parentPath.isEmpty()) return null
        val parent = getDocumentFile(context, parentPath)
        val parentUri = if (isSafUri(parentPath)) Uri.parse(parentPath) else parent?.uri
        if (parent == null && parentUri == null) return null

        // Only delete when a non-empty file already exists on non-SAF paths
        if (!isSafUri(normPath)) {
            try {
                val existing = getDocumentFile(context, normPath)
                if (existing != null && existing.exists() && existing.length() > 0) {
                    existing.delete()
                }
            } catch (ignored: Exception) {}
        }

        val targetParentUri = parent?.uri ?: parentUri!!
        val createdUri = try {
            DocumentsContract.createDocument(context.contentResolver, targetParentUri, resolvedMimeType, fileName)
                ?: parent?.createFile(resolvedMimeType, fileName)?.uri
        } catch (e: Exception) {
            try {
                parent?.createFile(resolvedMimeType, fileName)?.uri
                    ?: run {
                        val authority = targetParentUri.authority
                        val docId = try { DocumentsContract.getDocumentId(targetParentUri) } catch (ex: Exception) { null }
                        if (authority != null && docId != null) {
                            val directUri = DocumentsContract.buildDocumentUri(authority, docId)
                            DocumentsContract.createDocument(context.contentResolver, directUri, resolvedMimeType, fileName)
                        } else null
                    }
            } catch (e2: Exception) {
                null
            }
        } ?: return null

        return DocumentFile.fromSingleUri(context, createdUri)
    }

    /**
     * Best-effort file size for a SAF/content path. DocumentFile.length() is
     * lazy for some cloud providers (Google Drive, etc.) and can report 0
     * even for a file that clearly has content, which is what causes
     * download progress to look "stuck at 0%". Cross-check against the
     * OpenableColumns/Document cursor, which providers usually populate even
     * when the DocumentFile wrapper hasn't resolved a length yet.
     */
    fun getReliableSize(context: Context, path: String): Long {
        val uri = if (isSafUri(path)) Uri.parse(normalizeSafPath(path)) else getContentUri(context, path) ?: return 0L
        val doc = if (!isSafUri(path)) getDocumentFile(context, path) else null
        val fromDoc = doc?.length() ?: 0L
        if (fromDoc > 0) return fromDoc

        return try {
            context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    if (idx >= 0 && !c.isNull(idx)) c.getLong(idx) else 0L
                } else 0L
            } ?: 0L
        } catch (e: Exception) {
            0L
        }
    }

    /**
     * Some cloud providers - Google Drive chief among them - report a
     * COLUMN_DISPLAY_NAME with no extension for perfectly ordinary binary
     * files (a video or image uploaded through the web, say) even though the
     * MIME type is known and correct. Writing that name straight to local
     * storage lands on disk with no extension - "unknown file" the moment it
     * leaves this app (can't be opened as .mp4/.png by anything else). If the
     * name is missing an extension MimeTypeMap recognizes, but the MIME type
     * maps to a real one, append that instead of trusting the bare name.
     */
    fun ensureFileExtension(displayName: String, mimeType: String?): String {
        val existingExt = displayName.substringAfterLast('.', "")
        if (existingExt.isNotEmpty() && MimeTypeMap.getSingleton().hasExtension(existingExt.lowercase())) {
            return displayName
        }
        if (mimeType.isNullOrBlank()) return displayName
        val extFromMime = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) ?: return displayName
        if (existingExt.equals(extFromMime, ignoreCase = true)) return displayName
        return "$displayName.$extFromMime"
    }

    fun delete(context: Context, path: String): Boolean {
        val normalized = normalizeSafPath(path)
        val uri = try { Uri.parse(normalized) } catch (e: Exception) { null }

        // 1. Direct DocumentsContract delete on direct document URI (Google Drive and cloud providers require this!)
        if (uri != null && uri.scheme == "content") {
            val authority = uri.authority
            val docId = try { DocumentsContract.getDocumentId(uri) } catch (e: Exception) { null }
            if (authority != null && docId != null) {
                try {
                    val directUri = DocumentsContract.buildDocumentUri(authority, docId)
                    if (DocumentsContract.deleteDocument(context.contentResolver, directUri)) {
                        return true
                    }
                } catch (e: Exception) {
                    // fall through
                }
            }

            // 1b. Try with original URI (e.g. tree document URI)
            try {
                if (DocumentsContract.deleteDocument(context.contentResolver, uri)) {
                    return true
                }
            } catch (e: Exception) {
                // fall through
            }
        }

        // 2. Try DocumentFile deletion
        val doc = getDocumentFile(context, path)
        if (doc != null) {
            try {
                if (doc.delete()) return true
            } catch (e: Exception) {
                // fall through
            }
        }

        // 3. Fallback: DocumentsContract.removeDocument with parent DocumentFile or tree root
        if (uri != null && uri.scheme == "content") {
            try {
                val parentDoc = getOrCreateParentDocumentFile(context, path)
                if (parentDoc != null) {
                    if (DocumentsContract.removeDocument(context.contentResolver, uri, parentDoc.uri)) {
                        return true
                    }
                }
            } catch (e: Exception) {
                // fall through
            }

            try {
                val treeId = try { DocumentsContract.getTreeDocumentId(uri) } catch (e: Exception) { null }
                val authority = uri.authority
                if (treeId != null && authority != null) {
                    val treeBaseUri = DocumentsContract.buildTreeDocumentUri(authority, treeId)
                    val parentTreeUri = DocumentsContract.buildDocumentUriUsingTree(treeBaseUri, treeId)
                    if (DocumentsContract.removeDocument(context.contentResolver, uri, parentTreeUri)) {
                        return true
                    }
                }
            } catch (e: Exception) {
                // fall through
            }
        }
        return false
    }

    fun rename(context: Context, path: String, newName: String): Boolean {
        val doc = getDocumentFile(context, path) ?: return false
        return try {
            DocumentsContract.renameDocument(context.contentResolver, doc.uri, newName) != null
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Moves a document or folder within the same SAF DocumentProvider using DocumentsContract.moveDocument.
     * This performs an instantaneous native filesystem move inside the ExternalStorageProvider.
     */
    fun moveDocument(context: Context, sourcePath: String, targetParentPath: String): Boolean {
        val srcDoc = getDocumentFile(context, sourcePath) ?: return false
        val srcParentPath = sourcePath.substringBeforeLast("/", "")
        if (srcParentPath.isEmpty()) return false
        val srcParentDoc = getDocumentFile(context, srcParentPath) ?: return false
        val targetParentDoc = getDocumentFile(context, targetParentPath) ?: return false

        if (srcDoc.uri.authority != targetParentDoc.uri.authority) return false

        return try {
            val movedUri = DocumentsContract.moveDocument(
                context.contentResolver,
                srcDoc.uri,
                srcParentDoc.uri,
                targetParentDoc.uri
            )
            movedUri != null
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Copies a document or folder within the same SAF DocumentProvider using
     * DocumentsContract.copyDocument (API 24+). Provider-side equivalent of moveDocument()
     * -- all bytes are handled internally by ExternalStorageProvider so no data crosses the
     * JVM or the Binder boundary. Near-instant for Android/data and Android/obb copies.
     * Returns false if documents are from different authorities or if the operation fails.
     */
    fun copyDocument(context: Context, sourcePath: String, targetParentPath: String): Boolean {
        val srcDoc = getDocumentFile(context, sourcePath) ?: return false
        val targetParentDoc = getDocumentFile(context, targetParentPath) ?: return false
        if (srcDoc.uri.authority != targetParentDoc.uri.authority) return false
        return try {
            DocumentsContract.copyDocument(
                context.contentResolver,
                srcDoc.uri,
                targetParentDoc.uri
            ) != null
        } catch (e: Exception) {
            false
        }
    }

    // ---------------------------------------------------------------------
    // Streams & Descriptors (Fast I/O)
    // ---------------------------------------------------------------------

    fun openFileDescriptor(context: Context, path: String, mode: String = "r"): android.os.ParcelFileDescriptor? {
        val uri = getContentUri(context, path) ?: return null
        return try {
            context.contentResolver.openFileDescriptor(uri, mode)
        } catch (e: Exception) {
            null
        }
    }

    fun openFileDescriptorForNewFile(context: Context, path: String, mimeType: String? = null): android.os.ParcelFileDescriptor? {
        val doc = createFileDocument(context, path, mimeType) ?: return null
        return try {
            context.contentResolver.openFileDescriptor(doc.uri, "wt")
        } catch (e: Exception) {
            try {
                context.contentResolver.openFileDescriptor(doc.uri, "w")
            } catch (e2: Exception) {
                null
            }
        }
    }

    fun openInputStream(context: Context, path: String, signal: android.os.CancellationSignal? = null): InputStream? {
        if (isSafUri(path)) {
            val normalized = normalizeSafPath(path)
            val uri = Uri.parse(normalized)
            return try {
                if (signal != null) {
                    context.contentResolver.openFileDescriptor(uri, "r", signal)?.let {
                        android.os.ParcelFileDescriptor.AutoCloseInputStream(it)
                    } ?: context.contentResolver.openInputStream(uri)
                } else {
                    context.contentResolver.openInputStream(uri)
                }
            } catch (e: Exception) {
                try {
                    if (signal != null) {
                        context.contentResolver.openAssetFileDescriptor(uri, "r", signal)?.createInputStream()
                    } else {
                        context.contentResolver.openAssetFileDescriptor(uri, "r")?.createInputStream()
                    }
                } catch (e2: Exception) {
                    null
                }
            }
        }
        val doc = getDocumentFile(context, path) ?: return null
        return try {
            if (signal != null) {
                context.contentResolver.openFileDescriptor(doc.uri, "r", signal)?.let {
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(it)
                } ?: context.contentResolver.openInputStream(doc.uri)
            } else {
                context.contentResolver.openInputStream(doc.uri)
            }
        } catch (e: Exception) {
            try {
                if (signal != null) {
                    context.contentResolver.openAssetFileDescriptor(doc.uri, "r", signal)?.createInputStream()
                } else {
                    context.contentResolver.openAssetFileDescriptor(doc.uri, "r")?.createInputStream()
                }
            } catch (e2: Exception) {
                null
            }
        }
    }

    fun openOutputStreamForNewFile(context: Context, path: String, mimeType: String? = null): OutputStream? {
        val doc = createFileDocument(context, path, mimeType) ?: return null
        return try {
            context.contentResolver.openOutputStream(doc.uri, "wt")
                ?: context.contentResolver.openOutputStream(doc.uri)
        } catch (e: Exception) {
            try {
                context.contentResolver.openOutputStream(doc.uri)
            } catch (e2: Exception) {
                null
            }
        }
    }

    /**
     * Recursively traverses a restricted folder tree via SAF to find files matching [query].
     */
    fun searchFiles(
        context: Context,
        rootPath: String,
        query: String,
        filterType: FileType? = null,
        showHiddenFiles: Boolean = false,
        maxResults: Int = 100
    ): List<FileItem> {
        val sanitizedQuery = query.trim().lowercase()
        if (sanitizedQuery.isEmpty()) return emptyList()

        val results = mutableListOf<FileItem>()
        val queue = ArrayDeque<String>()
        queue.add(rootPath)
        var foldersScanned = 0
        val maxFolders = 150

        while (queue.isNotEmpty() && results.size < maxResults && foldersScanned < maxFolders) {
            val currentFolder = queue.removeFirst()
            foldersScanned++
            val children = try {
                listFiles(context, currentFolder)
            } catch (e: Exception) {
                emptyList()
            }
            for (child in children) {
                if (results.size >= maxResults) break
                if (!showHiddenFiles && child.name.startsWith(".")) continue

                if (child.isDirectory) {
                    if (filterType == null && child.name.lowercase().contains(sanitizedQuery)) {
                        results.add(child)
                    }
                    val childPath = if (child.file.path.startsWith("/content:/")) {
                        child.file.path.substring(1).replaceFirst("content:/", "content://")
                    } else {
                        child.file.path
                    }
                    queue.add(childPath)
                } else if (child.name.lowercase().contains(sanitizedQuery)) {
                    if (filterType == null || child.matchesCategory(filterType)) {
                        results.add(child)
                    }
                }
            }
        }
        return results.distinctBy { it.file.absolutePath }
    }
}