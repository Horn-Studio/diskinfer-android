package com.hornstudio.diskinfer.finetune

import android.content.Context
import org.json.JSONObject

/**
 * Small persistence layer for the fine-tune tab: the last used configuration and a
 * pointer to the most recent run directory. Training output itself lives in
 * `files/finetune/runs/<run-id>/` so it can be inspected or pulled with adb.
 */
class FineTunePrefs(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("diskinfer_finetune", Context.MODE_PRIVATE)

    fun loadConfig(): FineTuneConfig {
        val raw = prefs.getString(KEY_CONFIG, null) ?: return FineTuneConfig()
        return runCatching { FineTuneConfig.fromJson(JSONObject(raw)) }.getOrDefault(FineTuneConfig())
    }

    fun saveConfig(config: FineTuneConfig) {
        runCatching { prefs.edit().putString(KEY_CONFIG, config.toJson().toString()).apply() }
    }

    fun lastRunDir(): String? = prefs.getString(KEY_LAST_RUN, null)?.takeIf { it.isNotBlank() }

    fun saveLastRun(dir: String, exitCode: Int, adapter: String?) {
        runCatching {
            prefs.edit()
                .putString(KEY_LAST_RUN, dir)
                .putInt(KEY_LAST_EXIT, exitCode)
                .putString(KEY_LAST_ADAPTER, adapter ?: "")
                .apply()
        }
    }

    fun lastExitCode(): Int? {
        if (!prefs.contains(KEY_LAST_EXIT)) return null
        return prefs.getInt(KEY_LAST_EXIT, -1)
    }

    companion object {
        private const val KEY_CONFIG = "config"
        private const val KEY_LAST_RUN = "last_run"
        private const val KEY_LAST_EXIT = "last_exit"
        private const val KEY_LAST_ADAPTER = "last_adapter"
    }
}
