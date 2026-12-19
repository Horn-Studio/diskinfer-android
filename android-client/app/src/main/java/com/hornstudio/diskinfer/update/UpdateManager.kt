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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * In-app update support for the FULL client (完整版), backed by the public
 * ModelScope manifest:
 * https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/manifest.json
 *
 * The manifest publishes two app packages: the small main app
 * (`kind="app"`, `app/diskinfer-1.1.1.apk`) and the full client
 * (`kind="app-full"`, `app/diskinfer-full-1.1.1.apk`). This build must only
 * ever download the full package; the main app entry is deliberately skipped
 * even though it is listed in the same `files` array.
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
        val name: String,   // manifest group name, e.g. llamacpp / creation / finetune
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

    /**
     * Returns the full-client update when the manifest advertises something newer
     * than [currentVersionCode] (pass this build's own `BuildConfig.VERSION_CODE`),
     * respecting the user's skip choices.
     *
     * The manifest keeps the app version at the top level and lists every APK in
     * the top-level `files` array, where the full client is tagged `kind="app-full"`;
     * the `app` object only contains the main app package. So we look at both file
     * lists, drop the main package and pick the full one.
     */
    fun checkApp(context: Context, currentVersionCode: Int): AppUpdate? {
        if (isNeverCheck(context)) return null
        val json = fetchManifest()
        val file = findFullApk(json) ?: return null
        val manifestVersionCode = json.optInt(
            "versionCode",
            json.optJSONObject("app")?.optInt("versionCode", 0) ?: 0,
        )
        // Prefer a per-file versionCode when the manifest grows one for the full
        // package; today it shares the top-level app version.
        val targetVersionCode = file.optInt("versionCode", manifestVersionCode)
        if (targetVersionCode <= 0) return null
        if (targetVersionCode <= currentVersionCode) return null
        if (targetVersionCode == skippedVersion(context)) return null
        val url = file.optString("url").ifBlank {
            "https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/" +
                file.optString("path")
        }
        return AppUpdate(
            versionCode = targetVersionCode,
            versionName = file.optString("version").ifBlank {
                json.optString("appVersion", "1.1.1")
            },
            url = url,
            size = file.optLong("size", 0L),
            sha256 = file.optString("sha256", ""),
        )
    }

    /**
     * Lists engine/backend packages in the manifest (for the component update page).
     *
     * Both sections are flattened into one list: the settings page offers engine
     * zips through [com.hornstudio.diskinfer.engine.EnginePackInstaller] and
     * backend zips through
     * [com.hornstudio.diskinfer.optional.OptionalBackendManager]. Entries keep the
     * manifest order (engines before backends); ABI filtering happens in the UI
     * layer because only it knows Build.SUPPORTED_ABIS.
     */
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

    /** All APK entries, from the top-level `files` list plus the `app.files` list. */
    private fun apkFiles(json: JSONObject): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        fun collect(array: JSONArray?) {
            if (array == null) return
            for (i in 0 until array.length()) {
                val file = array.optJSONObject(i) ?: continue
                out.add(file)
            }
        }
        collect(json.optJSONArray("files"))
        collect(json.optJSONObject("app")?.optJSONArray("files"))
        return out
    }

    /**
     * Picks the full-client APK. Accepts `kind="app-full"` (current manifest) or a
     * path containing "full" as a fallback, and refuses anything that is the main
     * app package (`kind="app"` / `app/diskinfer-<version>.apk`).
     */
    private fun findFullApk(json: JSONObject): JSONObject? {
        val full = apkFiles(json).filter { file ->
            val path = file.optString("path")
            path.endsWith(".apk", ignoreCase = true) && isFullClientPackage(file, path)
        }
        if (full.isEmpty()) return null
        return full.firstOrNull { it.optString("kind").equals("app-full", ignoreCase = true) }
            ?: full.first()
    }

    private fun isFullClientPackage(file: JSONObject, path: String): Boolean {
        val kind = file.optString("kind")
        // never auto-update to the small main app package
        if (kind.equals("app", ignoreCase = true)) return false
        return kind.equals("app-full", ignoreCase = true) ||
            path.contains("full", ignoreCase = true)
    }

    /** Downloads [update]'s APK through DownloadManager; returns the download id. */
    fun downloadApk(context: Context, update: AppUpdate): Long {
        val name = "diskinfer-full-${update.versionCode}.apk"
        val request = DownloadManager.Request(Uri.parse(update.url))
            .setTitle("DisInfer 完整版更新 ${update.versionName}")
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
