package com.yoriva.patcher

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException

object StorageAccess {
    fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }

    fun hasLegacyWriteAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                ) == PackageManager.PERMISSION_GRANTED
        }

    fun ensureWritableDirectory(dir: File): File {
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Cannot create directory: ${dir.path}")
        }
        if (!dir.isDirectory) throw IOException("Not a directory: ${dir.path}")
        return dir
    }

    fun writeFileAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw IOException("No parent directory for ${target.path}")
        ensureWritableDirectory(parent)
        val tmp = File(parent, ".${target.name}.tmp-${Thread.currentThread().id}-${System.nanoTime()}")
        try {
            tmp.outputStream().use { it.write(bytes) }
            if (target.exists() && !target.delete()) {
                // Some OEM/file modes block truncation; replace via rename path.
                val backup = File(parent, ".${target.name}.bak-${System.nanoTime()}")
                if (!target.renameTo(backup)) {
                    throw IOException("Cannot replace existing file: ${target.path}")
                }
                if (!tmp.renameTo(target)) {
                    backup.renameTo(target)
                    throw IOException("Cannot move new file into place: ${target.path}")
                }
                backup.delete()
            } else if (!tmp.renameTo(target)) {
                // rename may fail across mounts; fall back to direct copy.
                tmp.inputStream().use { input -> target.outputStream().use { output -> input.copyTo(output) } }
                tmp.delete()
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    fun writeStreamAtomically(target: File, openInput: () -> java.io.InputStream) {
        val parent = target.parentFile ?: throw IOException("No parent directory for ${target.path}")
        ensureWritableDirectory(parent)
        val tmp = File(parent, ".${target.name}.tmp-${Thread.currentThread().id}-${System.nanoTime()}")
        try {
            openInput().use { input -> tmp.outputStream().use { output -> input.copyTo(output) } }
            if (target.exists() && !target.delete()) {
                val backup = File(parent, ".${target.name}.bak-${System.nanoTime()}")
                if (!target.renameTo(backup)) {
                    throw IOException("Cannot replace existing file: ${target.path}")
                }
                if (!tmp.renameTo(target)) {
                    backup.renameTo(target)
                    throw IOException("Cannot move new file into place: ${target.path}")
                }
                backup.delete()
            } else if (!tmp.renameTo(target)) {
                tmp.inputStream().use { input -> target.outputStream().use { output -> input.copyTo(output) } }
                tmp.delete()
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    fun explainWriteFailure(context: Context, target: File, err: Throwable): String {
        val detail = err.message ?: err.javaClass.simpleName
        val permHint = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager() ->
                "Grant \"All files access\" in Settings."
            Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q && !hasLegacyWriteAccess(context) ->
                "Grant Storage permission in Settings."
            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q ->
                "On Android 10 this path may be blocked by scoped storage. Grant Storage permission, or pick the cstrike folder using the system folder picker in Settings."
            else ->
                "Check storage permission or pick the cstrike folder using the system folder picker in Settings."
        }
        return "Cannot write ${target.path}: $detail. $permHint"
    }
}
