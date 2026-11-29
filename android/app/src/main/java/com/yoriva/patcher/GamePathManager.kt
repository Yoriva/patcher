package com.yoriva.patcher

import android.app.Application
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

object GamePathStore {
    private const val PREFS = "game_path_prefs"
    private const val KEY_ROOT = "game_root"

    fun read(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ROOT, null)
            ?.takeIf { it.isNotBlank() }

    fun write(context: Context, path: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().let { editor ->
            if (path.isNullOrBlank()) editor.remove(KEY_ROOT) else editor.putString(KEY_ROOT, path)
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

class GamePathManager(private val app: Application) {
    private val _root = MutableStateFlow(GamePathStore.read(app))
    val root: StateFlow<String?> = _root.asStateFlow()

    fun setRoot(path: String?) {
        val normalized = GamePathStore.normalize(path)
        if (normalized == _root.value) return
        _root.value = normalized
        GamePathStore.write(app, normalized)
    }

    fun clearRoot() = setRoot(null)
}
