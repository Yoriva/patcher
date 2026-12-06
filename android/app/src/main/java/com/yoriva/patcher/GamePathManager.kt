package com.yoriva.patcher

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

data class GamePathSelection(
    val rootPath: String? = null,
    val treeUri: String? = null,
    val treePath: String? = null,
    val label: String? = null,
    val gameRel: String? = null,
) {
    val hasTree: Boolean get() = !treeUri.isNullOrBlank()

    fun display(): String? =
        label?.takeIf { it.isNotBlank() }
            ?: rootPath
            ?: treeUri?.takeIf { it.isNotBlank() }?.let { uri ->
                runCatching { Uri.parse(uri).authority }.getOrNull() ?: uri
            }

    fun logicalRoot(): String? {
        rootPath?.takeIf { it.isNotBlank() }?.let { return it }
        val uri = treeUri?.takeIf { it.isNotBlank() }
        val path = treePath?.takeIf { it.isNotBlank() }
        if (path != null) {
            val rel = gameRel.orEmpty()
            return if (rel.isBlank()) {
                File(path).parentFile?.absolutePath ?: path
            } else {
                path
            }
        }
        if (uri != null) {
            val authority = runCatching { Uri.parse(uri).authority }.getOrNull() ?: "tree"
            return "/saf/$authority/${Integer.toHexString(uri.hashCode())}"
        }
        return null
    }
}

object GamePathStore {
    private const val PREFS = "game_path_prefs"
    private const val KEY_ROOT = "game_root"
    private const val KEY_URI = "game_tree_uri"
    private const val KEY_URI_PATH = "game_tree_uri_path"
    private const val KEY_LABEL = "game_tree_label"
    private const val KEY_GAME_REL = "game_tree_game_rel"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun read(context: Context): String? =
        prefs(context).getString(KEY_ROOT, null)?.takeIf { it.isNotBlank() }

    fun readUri(context: Context): String? =
        prefs(context).getString(KEY_URI, null)?.takeIf { it.isNotBlank() }

    fun readUriPath(context: Context): String? =
        prefs(context).getString(KEY_URI_PATH, null)?.takeIf { it.isNotBlank() }

    fun readLabel(context: Context): String? =
        prefs(context).getString(KEY_LABEL, null)?.takeIf { it.isNotBlank() }

    fun readGameRel(context: Context): String? =
        prefs(context).getString(KEY_GAME_REL, null)

    fun readSelection(context: Context): GamePathSelection = GamePathSelection(
        rootPath = read(context),
        treeUri = readUri(context),
        treePath = readUriPath(context),
        label = readLabel(context),
        gameRel = readGameRel(context),
    )

    fun logicalRoot(context: Context): String? = readSelection(context).logicalRoot()

    fun write(
        context: Context,
        rootPath: String?,
        treeUri: String?,
        treePath: String?,
        label: String?,
        gameRel: String?,
    ) {
        prefs(context).edit().apply {
            if (rootPath.isNullOrBlank()) remove(KEY_ROOT) else putString(KEY_ROOT, rootPath)
            if (treeUri.isNullOrBlank()) remove(KEY_URI) else putString(KEY_URI, treeUri)
            if (treePath.isNullOrBlank()) remove(KEY_URI_PATH) else putString(KEY_URI_PATH, treePath)
            if (label.isNullOrBlank()) remove(KEY_LABEL) else putString(KEY_LABEL, label)
            if (gameRel == null) remove(KEY_GAME_REL) else putString(KEY_GAME_REL, gameRel)
            apply()
        }
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    fun normalize(path: String?): String? {
        if (path.isNullOrBlank()) return null
        var current: File? = File(path).absoluteFile
        repeat(6) {
            val dir = current ?: return null
            if (!dir.exists()) return null
            if (File(dir, PatcherViewModel.GAME_CSTRIKE).isDirectory) return dir.absolutePath
            if (dir.name.equals(PatcherViewModel.GAME_CSTRIKE, ignoreCase = true)) {
                val parent = dir.parentFile
                if (parent != null && File(parent, PatcherViewModel.GAME_CSTRIKE).isDirectory) {
                    return parent.absolutePath
                }
            }
            current = dir.parentFile
        }
        return null
    }

    fun normalizeText(path: String?): String? {
        if (path.isNullOrBlank()) return null
        var current = File(path).absoluteFile
        val tailNames = setOf("amxmodx", "addons", "plugins", "scripting", "configs", "cstrike")
        while (current.name.lowercase() in tailNames) {
            if (current.name.equals(PatcherViewModel.GAME_CSTRIKE, ignoreCase = true)) {
                return current.parentFile?.absolutePath
            }
            current = current.parentFile ?: return null
        }
        return current.absolutePath
    }
}

object GamePathResolver {
    private fun documentId(uri: Uri): String? = runCatching {
        if (DocumentsContract.isTreeUri(uri)) {
            DocumentsContract.getTreeDocumentId(uri)
        } else {
            DocumentsContract.getDocumentId(uri)
        }
    }.getOrNull()

    fun resolveCandidates(uri: Uri, roots: List<String>, initialUri: Uri? = null): List<String> {
        val id = documentId(uri) ?: return emptyList()
        val separator = id.indexOf(':')
        val provider = if (separator >= 0) id.substring(0, separator) else "primary"
        val relative = if (separator >= 0) id.substring(separator + 1) else id
        if (relative.isBlank()) return emptyList()
        if (provider == "raw") return listOf(File(relative).absolutePath)
        val initialRelative = initialUri?.let(::documentId)
            ?.substringAfter(':')
            ?.trim('/')
            ?.takeIf { it.isNotBlank() }
        val absoluteLike = relative.startsWith("Android/") ||
            relative.startsWith("storage/") ||
            relative.startsWith("sdcard/") ||
            relative.startsWith("/")
        val external = Environment.getExternalStorageDirectory().absolutePath
        val candidates = buildList {
            if (absoluteLike) {
                add(File(external, relative).absolutePath)
                add(File("/$relative").absolutePath)
            } else {
                add(File(external, relative).absolutePath)
                add(File("/sdcard", relative).absolutePath)
                if (initialRelative != null && !relative.startsWith(initialRelative)) {
                    add(File(File(external, initialRelative), relative).absolutePath)
                }
                addAll(
                    roots.map { File(it, relative).absolutePath }
                        .filter { File(it).exists() }
                )
            }
            if (provider != "primary") add(File("/storage/$provider", relative).absolutePath)
        }
        val existing = candidates.filter { File(it).exists() }
        return (existing + candidates).distinct()
    }

    fun persist(context: Context, uri: Uri) {
        val resolver = context.contentResolver
        runCatching {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            resolver.takePersistableUriPermission(uri, flags)
        }.recoverCatching {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private data class TreeChild(val name: String, val mime: String)

    private fun treeChildren(context: Context, uri: Uri): List<TreeChild> = runCatching {
        val root = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, DocumentsContract.getDocumentId(root))
        context.contentResolver.query(
            children,
            arrayOf(
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ),
            null,
            null,
            null,
        )?.use { c ->
            val nameCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            buildList {
                while (c.moveToNext()) {
                    add(TreeChild(c.getString(nameCol).orEmpty(), c.getString(mimeCol).orEmpty()))
                }
            }
        }.orEmpty()
    }.getOrDefault(emptyList())

    fun displayLabel(context: Context, uri: Uri): String {
        val relative = runCatching { documentId(uri)?.substringAfter(':')?.trim('/') }.getOrNull()
        val authority = uri.authority.orEmpty()
        val pickedName = runCatching {
            val root = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
            context.contentResolver.query(
                root,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        return when {
            relative != null && relative.isNotBlank() && relative.contains('/') -> relative
            !pickedName.isNullOrBlank() -> pickedName
            relative != null && relative.isNotBlank() -> relative
            authority.isNotBlank() -> authority
            else -> uri.toString()
        }
    }

    fun gameRelativePath(context: Context, uri: Uri): String {
        val children = treeChildren(context, uri)
        if (children.any { it.name.equals(PatcherViewModel.GAME_CSTRIKE, true) && it.mime == DocumentsContract.Document.MIME_TYPE_DIR }) {
            return PatcherViewModel.GAME_CSTRIKE
        }
        val cstrikeMarkers = setOf(
            "maps", "addons", "dlls", "cl_dlls", "config.cfg", "valve.rc", "touch.cfg", "gfx", "sound",
        )
        if (children.any { it.name.lowercase() in cstrikeMarkers }) return ""
        return PatcherViewModel.GAME_CSTRIKE
    }
}

class GamePathManager(private val app: Application) {
    private val initial = GamePathStore.readSelection(app)
    private val _root = MutableStateFlow(initial.rootPath)
    val root: StateFlow<String?> = _root.asStateFlow()
    private val _treeUri = MutableStateFlow(initial.treeUri)
    val treeUri: StateFlow<String?> = _treeUri.asStateFlow()
    private val _label = MutableStateFlow(initial.display())
    val label: StateFlow<String?> = _label.asStateFlow()

    fun activeRoot(): String? =
        GamePathSelection(_root.value, _treeUri.value, GamePathStore.readUriPath(app), _label.value, GamePathStore.readGameRel(app))
            .logicalRoot()

    fun setSelection(
        rootPath: String?,
        treeUri: String?,
        treePath: String?,
        label: String?,
        gameRel: String?,
    ) {
        val normalized = GamePathStore.normalize(rootPath)
        val cleanUri = treeUri?.takeIf { it.isNotBlank() }
        val cleanLabel = label?.takeIf { it.isNotBlank() } ?: normalized
        _root.value = normalized
        _treeUri.value = cleanUri
        _label.value = cleanLabel
        GamePathStore.write(app, normalized, cleanUri, treePath, cleanLabel, gameRel)
    }

    fun clearRoot() {
        _root.value = null
        _treeUri.value = null
        _label.value = null
        GamePathStore.clear(app)
    }
}
