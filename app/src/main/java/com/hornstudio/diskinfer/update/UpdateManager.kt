package com.hornstudio.diskinfer.update

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Environment
import android.util.Log
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * App / engine update support, backed by the public ModelScope manifest:
 * https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/manifest.json
 *
 * Only the app APK update is handled here for now; engine and optional backend
 * packages are listed by the same manifest and installed through the component
 * pages (they keep their own version numbers).
 */
object UpdateManager {

    const val MANIFEST_URL =
        "https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/manifest.json"

    private const val PREFS = "update_prefs"
    private const val KEY_NEVER = "never"
    private const val KEY_SKIP_VERSION = "skip_version"

    data class AppUpdate(
        val versionCode: Int,
        val versionName: String,
        val url: String,
        val size: Long,
        val sha256: String,
    )

    data class ComponentInfo(
        val kind: String,   // engine | backend
        val name: String,
        val latest: String,
        val files: List<ComponentFile>,
    )

    data class ComponentFile(
        val path: String,
        val url: String,
        val abi: String,
        val size: Long,
        val sha256: String,
        val version: String,
    )

    fun isNeverCheck(context: Context): Boolean =
        prefs(context).getBoolean(KEY_NEVER, false)

    fun skippedVersion(context: Context): Int =
        prefs(context).getInt(KEY_SKIP_VERSION, -1)

    fun markNever(context: Context) {
        prefs(context).edit().putBoolean(KEY_NEVER, true).apply()
    }

    fun markSkippedVersion(context: Context, versionCode: Int) {
        prefs(context).edit().putInt(KEY_SKIP_VERSION, versionCode).apply()
    }

    fun resetPrefs(context: Context) {
        prefs(context).edit().clear().apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Fetches the manifest; throws on network / JSON errors. */
    fun fetchManifest(): JSONObject {
        val url = "$MANIFEST_URL?t=${System.currentTimeMillis()}"
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.requestMethod = "GET"
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("Cache-Control", "no-cache")
        val code = conn.responseCode
        if (code !in 200..299) throw IllegalStateException("更新服务器返回 HTTP $code")
        return JSONObject(conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
    }

    /** Returns an update newer than [currentVersionCode], respecting the user's skip choices. */
    fun checkApp(context: Context, currentVersionCode: Int): AppUpdate? {
        if (isNeverCheck(context)) return null
        val json = fetchManifest()
        val versionCode = json.optInt("versionCode", 0)
        if (versionCode <= currentVersionCode) return null
        if (versionCode == skippedVersion(context)) return null
        val app = json.optJSONObject("app") ?: json
        val files = app.optJSONArray("files") ?: json.optJSONArray("files") ?: return null
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        var fallback: JSONObject? = null
        for (i in 0 until files.length()) {
            val f = files.optJSONObject(i) ?: continue
            if (!f.optString("path").endsWith(".apk", ignoreCase = true)) continue
            // the manifest also offers the optional full client; only auto-update the main app
            if (f.optString("path").contains("full", ignoreCase = true)) continue
            if (f.optString("kind").equals("app-full", ignoreCase = true)) continue
            val fileAbi = f.optString("abi", "")
            if (fallback == null) fallback = f
            if (fileAbi.isBlank() || abi.contains(fileAbi) || f.optString("kind") == "app") {
                fallback = f
                if (fileAbi.isBlank() || abi.startsWith(fileAbi)) break
            }
        }
        val file = fallback ?: return null
        val url = file.optString("url").ifBlank {
            "https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/" +
                file.optString("path")
        }
        return AppUpdate(
            versionCode = versionCode,
            versionName = json.optString("appVersion", "1.1.1"),
            url = url,
            size = file.optLong("size", 0L),
            sha256 = file.optString("sha256", ""),
        )
    }

    /** Lists engine/backend packages in the manifest (for the component update page). */
    fun checkComponents(): List<ComponentInfo> {
        val json = fetchManifest()
        val out = ArrayList<ComponentInfo>()
        val engines = json.optJSONObject("engines")
        if (engines != null) {
            for (name in engines.keys()) {
                val item = engines.optJSONObject(name) ?: continue
                val latest = item.optString("latest", "")
                val versions = item.optJSONObject("versions") ?: continue
                val filesJson = versions.optJSONArray(latest) ?: continue
                val files = ArrayList<ComponentFile>()
                for (i in 0 until filesJson.length()) {
                    val f = filesJson.optJSONObject(i) ?: continue
                    files.add(fileOf(f))
                }
                if (files.isNotEmpty()) out.add(ComponentInfo("engine", name, latest, files))
            }
        }
        val backends = json.optJSONObject("backends")
        if (backends != null) {
            for (name in backends.keys()) {
                val item = backends.optJSONObject(name) ?: continue
                val latest = item.optString("latest", "")
                val versions = item.optJSONObject("versions") ?: continue
                val filesJson = versions.optJSONArray(latest) ?: continue
                val files = ArrayList<ComponentFile>()
                for (i in 0 until filesJson.length()) {
                    val f = filesJson.optJSONObject(i) ?: continue
                    files.add(fileOf(f))
                }
                if (files.isNotEmpty()) out.add(ComponentInfo("backend", name, latest, files))
            }
        }
        return out
    }

    private fun fileOf(f: JSONObject): ComponentFile {
        val path = f.optString("path")
        return ComponentFile(
            path = path,
            url = f.optString("url").ifBlank {
                "https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/$path"
            },
            abi = f.optString("abi", ""),
            size = f.optLong("size", 0L),
            sha256 = f.optString("sha256", ""),
            version = f.optString("version", ""),
        )
    }

    /** Downloads [update]'s APK through DownloadManager; returns the download id. */
    fun downloadApk(context: Context, update: AppUpdate): Long {
        val name = "diskinfer-${update.versionCode}.apk"
        val request = DownloadManager.Request(Uri.parse(update.url))
            .setTitle("DisInfer 更新 ${update.versionName}")
            .setDescription("正在下载新版本…")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, name)
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(false)
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        return manager.enqueue(request)
    }

    fun downloadedFile(context: Context, downloadId: Long): File? {
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val query = DownloadManager.Query().setFilterById(downloadId)
        manager.query(query).use { cursor ->
            if (cursor == null || !cursor.moveToFirst()) return null
            val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            if (status != DownloadManager.STATUS_SUCCESSFUL) return null
            val localUri = cursor.getString(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))
            val path = cursor.getString(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_FILENAME))
            if (path != null) return File(path)
            if (localUri != null) return runCatching { File(Uri.parse(localUri).path!!) }.getOrNull()
        }
        return null
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1024 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Installs a downloaded APK through FileProvider. Returns false when no viewer is found. */
    fun installApk(context: Context, apk: File): Boolean {
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apk,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.onFailure { Log.e("UpdateManager", "install failed", it) }.getOrDefault(false)
    }

    /** Registers a one-shot download-complete receiver; returns an unregister lambda. */
    fun registerDownloadReceiver(
        context: Context,
        downloadId: Long,
        onReady: (File) -> Unit,
        onError: (String) -> Unit,
    ): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                if (id != downloadId) return
                val file = downloadedFile(ctx, downloadId)
                if (file != null) onReady(file) else onError("下载失败或文件不存在")
            }
        }
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        return { runCatching { context.unregisterReceiver(receiver) } }
    }
}
