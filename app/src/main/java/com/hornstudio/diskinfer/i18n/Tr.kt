package com.hornstudio.diskinfer.i18n

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import org.json.JSONObject
import java.io.File

/**
 * Lightweight external language-pack runtime.
 *
 * Default shell is zh-CN and uses the original Chinese literals as keys.  The
 * en / zh-TW packs are plain JSON maps under assets/lang or files/lang, so they
 * can be replaced without rebuilding the APK.
 */
object Tr {
    private val version = mutableIntStateOf(0)
    private const val PREFS = "horn_language"
    private const val KEY = "code"

    @Volatile
    private var code: String = "zh-CN"

    @Volatile
    private var map: Map<String, String> = emptyMap()

    fun current(): String = code

    fun init(context: Context) {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "zh-CN") ?: "zh-CN"
        load(context, saved)
    }

    fun setLanguage(context: Context, newCode: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, newCode).apply()
        load(context, newCode)
        version.intValue++
    }

    private fun load(context: Context, newCode: String) {
        code = newCode
        if (newCode == "zh-CN") {
            map = emptyMap()
            return
        }
        map = runCatching {
            val external = File(context.filesDir, "lang/$newCode.json")
            val text = if (external.isFile) external.readText()
            else context.assets.open("lang/$newCode.json").bufferedReader().use { it.readText() }
            val obj = JSONObject(text)
            buildMap {
                obj.keys().forEach { k -> put(k, obj.optString(k, k)) }
            }
        }.getOrDefault(emptyMap())
    }

    fun t(text: String): String {
        if (code == "zh-CN") return text
        return map[text] ?: text
    }

    /** 格式化翻译：key 是带 %s/%d/%.1f 占位符的中文模板，args 为对应值 */
    fun f(template: String, vararg args: Any): String {
        val translated = t(template)
        return if (args.isEmpty()) translated else runCatching { String.format(java.util.Locale.US, translated, *args) }.getOrDefault(translated)
    }

    /** Must be called from composition so a language change triggers recomposition. */
    @Composable
    fun ui(text: String): String {
        version.intValue
        return t(text)
    }
}
