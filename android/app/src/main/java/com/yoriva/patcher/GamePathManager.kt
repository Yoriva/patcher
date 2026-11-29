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

object GamePathStore {
    private const val PREFS = "game_path_prefs"
    private const val KEY_ROOT = "game_root"
    private const val KEY_URI = "game_tree_uri"

    fun read(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ROOT, null)
            ?.takeIf { it.isNotBlank() }

    fun readUri(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_URI, null)
            ?.takeIf { it.isNotBlank() }

    fun write(context: Context, path: String?, uri: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().let { editor ->
            if (path.isNullOrBlank()) {
                editor.remove(KEY_ROOT)
                editor.remove(KEY_URI)
            } else {
                editor.putString(KEY_ROOT, path)
                if (uri.isNullOrBlank()) editor.remove(KEY_URI) else editor.putString(KEY_URI, uri)
            }
            editor.apply()
        }
    }

    fun normalize(path: String?): String? {
        if (path.isNullOrBlank()) return null
        var current: File? = File(path).absoluteFile
        repeat(6) {
            val dir = current ?: return@repeat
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
            relative.startsWith("/") ||
            (initialRelative != null && relative.startsWith(initialRelative))
        val external = Environment.getExternalStorageDirectory().absolutePath
        val bases = buildList {
            if (initialRelative != null && !absoluteLike) add("$external/$initialRelative")
            add(external)
            add("/sdcard")
            addAll(roots)
            if (provider != "primary") add("/storage/$provider")
        }.distinct()
        return bases.map { File(it, relative).absolutePath }.distinct()
    }

    fun persist(context: Context, uri: Uri) {
        runCatching {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(uri, flags)
        }
    }
}

class GamePathManager(private val app: Application) {
    private val _root = MutableStateFlow(GamePathStore.read(app))
    val root: StateFlow<String?> = _root.asStateFlow()
    private val _treeUri = MutableStateFlow(GamePathStore.readUri(app))
    val treeUri: StateFlow<String?> = _treeUri.asStateFlow()

    fun setRoot(path: String?, uri: String?) {
        val normalized = GamePathStore.normalize(path)
        _root.value = normalized
        _treeUri.value = uri?.takeIf { normalized != null }
        GamePathStore.write(app, normalized, _treeUri.value)
    }

    fun clearRoot() = setRoot(null, null)
}
