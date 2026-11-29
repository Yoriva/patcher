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
        val dir = File(path).absoluteFile
        if (dir.name.equals(PatcherViewModel.GAME_CSTRIKE, ignoreCase = true) ||
            File(dir, "addons/amxmodx").isDirectory
        ) {
            return dir.parentFile
                ?.takeIf { File(it, PatcherViewModel.GAME_CSTRIKE).isDirectory }
                ?.absolutePath
        }
        return dir.takeIf { File(it, PatcherViewModel.GAME_CSTRIKE).isDirectory }?.absolutePath
    }
}

object GamePathResolver {
    fun resolve(uri: Uri): String? = runCatching {
        val id = if (DocumentsContract.isTreeUri(uri)) {
            DocumentsContract.getTreeDocumentId(uri)
        } else {
            DocumentsContract.getDocumentId(uri)
        }
        val separator = id.indexOf(':')
        val provider = if (separator >= 0) id.substring(0, separator) else "primary"
        val relative = if (separator >= 0) id.substring(separator + 1) else id
        if (relative.isBlank()) return null
        when (provider) {
            "raw" -> File(relative).absolutePath
            "primary" -> File(Environment.getExternalStorageDirectory(), relative).absolutePath
            else -> File(File("/storage", provider), relative).absolutePath
        }
    }.getOrNull()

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
