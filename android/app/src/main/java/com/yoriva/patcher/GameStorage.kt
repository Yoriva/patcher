package com.yoriva.patcher

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException

object GameStorage {
    data class Tree(val uri: Uri, val gameRel: String)

    fun tree(context: Context): Tree? {
        val uri = GamePathStore.readUri(context)?.let(Uri::parse) ?: return null
        val writable = runCatching {
            context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
        }.getOrDefault(false)
        if (!writable) return null
        val rel = GamePathStore.readGameRel(context) ?: GamePathResolver.gameRelativePath(context, uri)
        return Tree(uri, rel)
    }

    fun hasTree(context: Context): Boolean = tree(context) != null

    fun relativePath(context: Context, gameDir: File, target: File): String? {
        val tree = tree(context) ?: return null
        val parts = baseParts(tree, gameDir, target) ?: return null
        return parts.joinToString("/")
    }

    fun exists(context: Context, gameDir: File, target: File, directory: Boolean? = null): Boolean {
        if (target.exists() && (directory == null || target.isDirectory == directory)) return true
        val doc = document(context, gameDir, target) ?: return false
        if (directory == null) return true
        return isDirectory(context, doc) == directory
    }

    fun isDirectory(context: Context, gameDir: File, target: File): Boolean =
        exists(context, gameDir, target, directory = true)

    fun readText(context: Context, gameDir: File, target: File): String? =
        readBytes(context, gameDir, target)?.toString(Charsets.UTF_8)

    fun readBytes(context: Context, gameDir: File, target: File): ByteArray? {
        if (target.isFile) return runCatching { target.readBytes() }.getOrNull()
        val doc = document(context, gameDir, target) ?: return null
        return runCatching {
            context.contentResolver.openInputStream(doc)?.use { it.readBytes() }
        }.getOrNull()
    }

    fun writeText(context: Context, gameDir: File, target: File, text: String) {
        writeBytes(context, gameDir, target, text.toByteArray())
    }

    fun writeBytes(context: Context, gameDir: File, target: File, bytes: ByteArray) {
        val direct = runCatching {
            StorageAccess.writeFileAtomically(target, bytes)
            true
        }.getOrDefault(false)
        if (direct) return
        val doc = document(context, gameDir, target, createDirs = true, createFile = true)
            ?: throw IOException("Cannot create ${target.path}")
        context.contentResolver.openOutputStream(doc, "wt")?.use { it.write(bytes) }
            ?: throw IOException("Cannot open ${target.path} for writing")
    }

    fun ensureDirectory(context: Context, gameDir: File, target: File) {
        if (target.isDirectory) return
        if (target.mkdirs() || target.isDirectory) return
        document(context, gameDir, target, createDirs = true, createFile = false)
            ?: throw IOException("Cannot create directory ${target.path}")
    }

    fun listNames(context: Context, gameDir: File, target: File): List<String> {
        if (target.isDirectory) {
            return target.list()?.toList().orEmpty()
        }
        val doc = document(context, gameDir, target) ?: return emptyList()
        return childNames(context.contentResolver, tree(context)?.uri, doc)
    }

    data class Entry(
        val name: String,
        val uri: Uri,
        val isDirectory: Boolean,
        val size: Long,
        val lastModified: Long,
        /** Path relative to the walked root, '/' separated (== name for direct children). */
        val relPath: String = name,
    )

    /**
     * One listing query per directory returning everything a recursive copy
     * or fingerprint needs (including each child's document Uri, so callers
     * can open streams without re-walking the tree per file).
     */
    fun listEntries(context: Context, gameDir: File, target: File): List<Entry> {
        if (target.isDirectory) {
            return target.listFiles().orEmpty().map { f ->
                Entry(f.name, Uri.fromFile(f), f.isDirectory, f.length(), f.lastModified())
            }
        }
        val tree = tree(context) ?: return emptyList()
        val doc = document(context, gameDir, target) ?: return emptyList()
        return childEntries(context.contentResolver, tree, doc)
    }

    private fun childEntries(resolver: ContentResolver, tree: Tree, parentDoc: Uri): List<Entry> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            tree.uri, DocumentsContract.getDocumentId(parentDoc),
        )
        return resolver.query(
            children,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            ),
            null, null, null,
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
            val modCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            buildList {
                while (c.moveToNext()) {
                    add(
                        Entry(
                            name = c.getString(nameCol).orEmpty(),
                            uri = DocumentsContract.buildDocumentUriUsingTree(tree.uri, c.getString(idCol)),
                            isDirectory = c.getString(mimeCol) == DocumentsContract.Document.MIME_TYPE_DIR,
                            size = c.getLong(sizeCol),
                            lastModified = c.getLong(modCol),
                        ),
                    )
                }
            }
        }.orEmpty()
    }

    /**
     * Recursive listing of [target]'s subtree (directories and files, each
     * with a root-relative [Entry.relPath]). Unlike repeated [listEntries]
     * calls this resolves the target document only once and then spends a
     * single listing query per directory, carrying child document Uris
     * down the walk instead of re-walking the path for every folder.
     */
    fun walkEntries(context: Context, gameDir: File, target: File): List<Entry> {
        if (target.isDirectory) {
            val out = mutableListOf<Entry>()
            fun walk(dir: File, rel: String) {
                for (f in dir.listFiles().orEmpty()) {
                    val childRel = if (rel.isEmpty()) f.name else "$rel/${f.name}"
                    out += Entry(f.name, Uri.fromFile(f), f.isDirectory, f.length(), f.lastModified(), childRel)
                    if (f.isDirectory) walk(f, childRel)
                }
            }
            walk(target, "")
            return out
        }
        val tree = tree(context) ?: return emptyList()
        val root = document(context, gameDir, target) ?: return emptyList()
        val resolver = context.contentResolver
        val out = mutableListOf<Entry>()
        fun walk(doc: Uri, rel: String) {
            for (e in childEntries(resolver, tree, doc)) {
                val childRel = if (rel.isEmpty()) e.name else "$rel/${e.name}"
                val child = e.copy(relPath = childRel)
                out += child
                if (child.isDirectory) walk(child.uri, childRel)
            }
        }
        walk(root, "")
        return out
    }

    fun delete(context: Context, gameDir: File, target: File): Boolean {
        if (target.exists() && target.delete()) return true
        val doc = document(context, gameDir, target) ?: return false
        return runCatching { DocumentsContract.deleteDocument(context.contentResolver, doc) }.getOrDefault(false)
    }

    fun rename(context: Context, gameDir: File, target: File, newName: String): Boolean {
        val renamed = File(target.parentFile, newName)
        if (target.exists() && target.renameTo(renamed)) return true
        val doc = document(context, gameDir, target) ?: return false
        return runCatching {
            DocumentsContract.renameDocument(context.contentResolver, doc, newName)
            true
        }.getOrDefault(false)
    }

    private fun baseParts(tree: Tree, gameDir: File, target: File): List<String>? {
        val rel = relativeParts(gameDir, target) ?: return null
        val game = tree.gameRel.trim('/').split('/').filter { it.isNotBlank() }
        return game + rel
    }

    private fun relativeParts(base: File, target: File): List<String>? {
        val basePath = base.absoluteFile.path.trimEnd('/')
        val targetPath = target.absoluteFile.path.trimEnd('/')
        if (targetPath == basePath) return emptyList()
        if (!targetPath.startsWith("$basePath/")) return null
        return targetPath.removePrefix("$basePath/").split('/').filter { it.isNotBlank() }
    }

    private fun rootUri(tree: Tree): Uri =
        DocumentsContract.buildDocumentUriUsingTree(tree.uri, DocumentsContract.getTreeDocumentId(tree.uri))

    private fun document(
        context: Context,
        gameDir: File,
        target: File,
        createDirs: Boolean = false,
        createFile: Boolean = false,
    ): Uri? {
        val tree = tree(context) ?: return null
        val parts = baseParts(tree, gameDir, target) ?: return null
        return resolveParts(context, tree, parts, createDirs, createFile)
    }

    private fun resolveParts(
        context: Context,
        tree: Tree,
        parts: List<String>,
        createDirs: Boolean,
        createFile: Boolean,
    ): Uri? {
        val resolver = context.contentResolver
        var current = rootUri(tree)
        if (parts.isEmpty()) return current
        parts.forEachIndexed { index, part ->
            val last = index == parts.lastIndex
            val existing = findChild(resolver, tree.uri, current, part)
            current = when {
                existing != null -> existing
                createDirs && (!last || !createFile) ->
                    DocumentsContract.createDocument(resolver, current, DocumentsContract.Document.MIME_TYPE_DIR, part)
                        ?: return null
                createFile && last ->
                    DocumentsContract.createDocument(resolver, current, mimeFor(part), part)
                        ?: return null
                else -> return null
            }
        }
        return current
    }

    private fun findChild(resolver: ContentResolver, treeUri: Uri, parent: Uri, name: String): Uri? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, DocumentsContract.getDocumentId(parent))
        resolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (c.moveToNext()) {
                if (c.getString(nameCol) == name) {
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(idCol))
                }
            }
        }
        return null
    }

    private fun childNames(resolver: ContentResolver, treeUri: Uri?, parent: Uri): List<String> {
        if (treeUri == null) return emptyList()
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, DocumentsContract.getDocumentId(parent))
        return resolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { c ->
            val nameCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            buildList {
                while (c.moveToNext()) add(c.getString(nameCol).orEmpty())
            }
        }.orEmpty()
    }

    private fun isDirectory(context: Context, doc: Uri): Boolean = runCatching {
        context.contentResolver.query(
            doc,
            arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE),
            null,
            null,
            null,
        )?.use { c ->
            c.moveToFirst() && c.getString(0) == DocumentsContract.Document.MIME_TYPE_DIR
        } ?: false
    }.getOrDefault(false)

    private fun mimeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "txt", "cfg", "ini", "rc", "lst", "sma", "inc", "log" -> "text/plain"
        "json" -> "application/json"
        "bmp" -> "image/bmp"
        "png" -> "image/png"
        "wav" -> "audio/wav"
        "mp3" -> "audio/mpeg"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }
}
