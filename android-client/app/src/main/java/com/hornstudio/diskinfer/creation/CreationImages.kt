/*
 * Portions of this file are adapted from Local Dream
 * (https://github.com/xororz/local-dream), Copyright (c) xororz and
 * contributors, licensed under Attribution-NonCommercial 4.0 International
 * (CC BY-NC 4.0). See app/src/main/assets/creation/NOTICE.txt.
 */

package com.hornstudio.diskinfer.creation

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Saves generated PNGs. On API 29+ MediaStore inserts need no permission; on
 * older releases the app already declares WRITE_EXTERNAL_STORAGE
 * (maxSdkVersion 28) and the screen requests it before calling this.
 *
 * Never deletes or rewrites an existing image: every save gets a fresh name.
 */
object CreationImages {

    private const val ALBUM = "diskinfer"

    fun needsLegacyPermission(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    fun hasLegacyPermission(context: Context): Boolean = !needsLegacyPermission() ||
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED

    fun fileName(seed: Long): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return "hornai-$stamp-${seed}.png"
    }

    fun save(context: Context, bitmap: Bitmap, seed: Long): Result<String> {
        val name = fileName(seed)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveToMediaStore(context, bitmap, name)
        } else {
            saveToPublicPictures(context, bitmap, name)
        }
    }

    private fun saveToMediaStore(context: Context, bitmap: Bitmap, name: String): Result<String> {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/" + ALBUM,
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return Result.failure(IllegalStateException("无法创建相册条目"))
            try {
                val out = resolver.openOutputStream(uri)
                    ?: return Result.failure(IllegalStateException("无法写入相册"))
                out.use { stream -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream) }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                Result.success("已保存到相册 Pictures/$ALBUM/$name")
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                Result.failure(t)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    @Suppress("DEPRECATION")
    private fun saveToPublicPictures(context: Context, bitmap: Bitmap, name: String): Result<String> {
        if (!hasLegacyPermission(context)) {
            return Result.failure(IllegalStateException("需要存储权限才能保存到相册"))
        }
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            ALBUM,
        )
        return try {
            if (!dir.exists() && !dir.mkdirs()) {
                return fallbackToAppDir(context, bitmap, name)
            }
            val target = File(dir, name)
            FileOutputStream(target).use { stream ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            }
            MediaScannerConnection.scanFile(
                context,
                arrayOf(target.absolutePath),
                arrayOf("image/png"),
                null,
            )
            Result.success("已保存到相册 Pictures/$ALBUM/$name")
        } catch (t: Throwable) {
            fallbackToAppDir(context, bitmap, name)
        }
    }

    private fun fallbackToAppDir(context: Context, bitmap: Bitmap, name: String): Result<String> {
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir, ALBUM)
        return try {
            dir.mkdirs()
            val target = File(dir, name)
            FileOutputStream(target).use { stream ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            }
            Result.success("无法写入公共相册，已保存到应用目录：${target.absolutePath}")
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }
}
