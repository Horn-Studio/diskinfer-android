
package com.hornstudio.diskinfer.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Minimal Android WebView port of the browser userscript runtime used by
 * 网盘直链下载助手 6.2.7 (AGPL-3.0-or-later, YouXiaoHou).
 *
 * The userscript itself is kept verbatim in assets/remote/panlinker.user.js.
 * This file provides the GM_* shims, the @require libraries, and a bridge for
 * requests/cookies/clipboard because Android WebView has no userscript manager.
 */
object RemoteUserscript {
    private const val TAG = "HornUserscript"

    private val providerHosts = listOf(
        "pan.baidu.com", "yun.baidu.com", "openapi.baidu.com",
        "aliyundrive.com", "alipan.com", "cloud.189.cn",
        "pan.xunlei.com", "pan.quark.cn", "yun.139.com", "caiyun.139.com",
    )

    val quickSites = listOf(
        "百度网盘" to "https://pan.baidu.com/disk/main",
        "阿里云盘" to "https://www.alipan.com/drive",
        "天翼云盘" to "https://cloud.189.cn/web/main",
        "迅雷云盘" to "https://pan.xunlei.com/",
        "夸克网盘" to "https://pan.quark.cn/",
        "移动云盘" to "https://yun.139.com/",
    )

    fun isProvider(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return providerHosts.any { url.contains(it, ignoreCase = true) }
    }

    /** full JS bundle: libs + GM shims + userscript (guarded once per page) */
    fun build(context: Context): String {
        val deps = listOf(
            "remote/jquery.min.js",
            "remote/sweetalert2.all.min.js",
            "remote/md5.min.js",
        ).joinToString("\n") { readAsset(context, it) }
        val script = readAsset(context, "remote/panlinker.user.js")
        return buildString {
            append(deps)
            append("\n;\n")
            append(GM_SHIM)
            append("\n;(function(){ if (window.__HORN_PANLINKER_LOADED__) return; window.__HORN_PANLINKER_LOADED__ = true;\n")
            append(script)
            append("\n})();\n")
        }
    }

    private fun readAsset(context: Context, path: String): String =
        context.assets.open(path).use { it.readBytes().toString(Charsets.UTF_8) }

    fun attach(webView: WebView, context: Context, onOpen: (String) -> Unit, onToast: (String) -> Unit) {
        webView.addJavascriptInterface(WebViewBridge(context, onOpen, onToast), "HornBridge")
    }

    fun inject(webView: WebView, context: Context) {
        webView.evaluateJavascript(build(context), null)
    }

    // ------------------------------------------------------------------ bridge
    class WebViewBridge(
        private val context: Context,
        private val onOpen: (String) -> Unit,
        private val onToast: (String) -> Unit,
    ) {
        private val main = Handler(Looper.getMainLooper())
        private val clipboard: ClipboardManager? =
            context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

        @JavascriptInterface
        fun request(
            method: String,
            url: String,
            headersJson: String,
            body: String?,
            timeoutMs: Int,
            referer: String?,
        ): String {
            return runCatching {
                val headers = JSONObject(headersJson.ifBlank { "{}" })
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.requestMethod = method.uppercase().ifBlank { "GET" }
                conn.connectTimeout = 20_000
                conn.readTimeout = timeoutMs.coerceIn(5_000, 180_000)
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("Accept-Encoding", "identity")
                conn.setRequestProperty("User-Agent", USER_AGENT)
                val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
                if (!cookie.isNullOrBlank()) conn.setRequestProperty("Cookie", cookie)
                if (!referer.isNullOrBlank()) {
                    conn.setRequestProperty("Referer", referer)
                    runCatching {
                        val u = Uri.parse(referer)
                        conn.setRequestProperty("Origin", "${u.scheme}://${u.host}")
                    }
                }
                headers.keys().forEach { k ->
                    val v = headers.optString(k)
                    if (v.isNotBlank()) conn.setRequestProperty(k, v)
                }
                if (body != null && conn.requestMethod != "GET" && conn.requestMethod != "HEAD") {
                    conn.doOutput = true
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val status = conn.responseCode
                val stream = if (status in 200..399) conn.inputStream else conn.errorStream
                val text = stream?.use { input ->
                    BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
                } ?: ""
                val responseHeaders = JSONObject()
                conn.headerFields.forEach { (k, values) ->
                    if (k != null && !values.isNullOrEmpty()) responseHeaders.put(k, values.joinToString(", "))
                }
                JSONObject().apply {
                    put("ok", status in 200..399)
                    put("status", status)
                    put("statusText", conn.responseMessage ?: "")
                    put("finalUrl", conn.url?.toString() ?: url)
                    put("text", text)
                    put("headers", responseHeaders)
                }.toString()
            }.getOrElse { e ->
                JSONObject().apply {
                    put("ok", false)
                    put("status", 0)
                    put("error", e.message ?: e.javaClass.simpleName)
                    put("text", "")
                }.toString()
            }
        }

        @JavascriptInterface
        fun cookies(url: String, name: String): String {
            return runCatching {
                val raw = CookieManager.getInstance().getCookie(url) ?: ""
                val out = JSONArray()
                raw.split(';').forEach { part ->
                    val idx = part.indexOf('=')
                    if (idx <= 0) return@forEach
                    val n = part.substring(0, idx).trim()
                    val v = part.substring(idx + 1).trim()
                    if (name.isNotBlank() && !name.equals(n, true)) return@forEach
                    out.put(JSONObject().put("name", n).put("value", v))
                }
                out.toString()
            }.getOrDefault("[]")
        }

        @JavascriptInterface
        fun copy(text: String) {
            main.post {
                runCatching { clipboard?.setPrimaryClip(ClipData.newPlainText("panlinker", text)) }
            }
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            main.post {
                runCatching {
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } else {
                        onOpen(url)
                    }
                }
            }
        }

        @JavascriptInterface
        fun toast(text: String) {
            main.post { onToast(text) }
        }

        @JavascriptInterface
        fun log(text: String) {
            Log.d(TAG, text)
        }
    }

    private val USER_AGENT: String =
        "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    private val GM_SHIM = """
;(function () {
  if (window.__HORN_GM_SHIM__) return;
  window.__HORN_GM_SHIM__ = true;
  const bridge = window.HornBridge;
  const storeKey = '__HORN_GM_STORE__';
  function readStore() { try { return JSON.parse(localStorage.getItem(storeKey) || '{}'); } catch (e) { return {}; } }
  function writeStore(o) { try { localStorage.setItem(storeKey, JSON.stringify(o)); } catch (e) {} }
  window.unsafeWindow = window;
  window.GM_info = {
    script: {
      name: '网盘直链下载助手', namespace: 'https://github.com/syhyz1990/baiduyun',
      version: '6.2.7', author: 'YouXiaoHou',
      description: 'Android WebView port (AGPL-3.0-or-later)'
    },
    scriptHandler: 'diskinfer WebView', version: 'dev'
  };
  window.GM_getValue = function (k, d) {
    const o = readStore();
    if (o[k] === undefined) return d;
    return o[k];
  };
  window.GM_setValue = function (k, v) { const o = readStore(); o[k] = v; writeStore(o); };
  window.GM_deleteValue = function (k) { const o = readStore(); delete o[k]; writeStore(o); };
  window.GM_setClipboard = function (t) { bridge.copy(String(t)); };
  window.GM_openInTab = function (u) { bridge.openUrl(String(u)); };
  window.GM_registerMenuCommand = function (label, cb) {
    try {
      const b = document.createElement('button');
      b.textContent = label;
      b.style.cssText = 'position:fixed;right:12px;bottom:80px;z-index:2147483647;padding:8px 12px;border-radius:8px;border:0;background:#0b57d0;color:#fff;font-size:13px;box-shadow:0 2px 8px #0006';
      b.onclick = function () { try { cb(); } catch (e) { bridge.log('menu error: ' + e); } };
      document.documentElement.appendChild(b);
    } catch (e) {}
  };
  window.GM_addStyle = function (css) {
    try {
      const s = document.createElement('style'); s.textContent = css;
      (document.head || document.documentElement).appendChild(s);
    } catch (e) {}
  };
  window.GM_cookie = function (action, details, cb) {
    try {
      if (action === 'list') {
        const list = JSON.parse(bridge.cookies(location.href, (details && details.name) || ''));
        cb(list, undefined);
      } else {
        cb(undefined, 'unsupported');
      }
    } catch (e) { cb(undefined, String(e)); }
  };
  function toResponse(r, type) {
    let text = r.text || '';
    let response = text;
    if (type === 'json') {
      try { response = JSON.parse(text); } catch (e) { response = text; }
    }
    return {
      readyState: 4, status: r.status || 0, statusText: r.statusText || '',
      finalUrl: r.finalUrl || '', responseText: text, response: response,
      responseHeaders: r.headers ? Object.keys(r.headers).map(function(k){return k + ': ' + r.headers[k];}).join('\r\n') : '',
      error: r.ok ? undefined : (r.error || 'HTTP ' + (r.status || 0))
    };
  }
  window.GM_xmlhttpRequest = function (opts) {
    const method = (opts.method || 'GET').toUpperCase();
    const headers = opts.headers || {};
    const type = opts.responseType || 'text';
    const timeout = opts.timeout || 60000;
    let finished = false;
    const handle = { abort: function () { finished = true; } };
    setTimeout(function () {
      if (finished) return;
      let raw;
      try {
        raw = bridge.request(method, opts.url, JSON.stringify(headers), opts.data || null, timeout, opts.referer || location.href);
      } catch (e) {
        raw = JSON.stringify({ ok: false, status: 0, error: String(e), text: '' });
      }
      let r; try { r = JSON.parse(raw); } catch (e) { r = { ok: false, status: 0, error: String(e), text: '' }; }
      if (finished) return;
      finished = true;
      const response = toResponse(r, type);
      if (!r.ok) {
        try { if (opts.onerror) opts.onerror(response); } catch (e) {}
        return;
      }
      try {
        if (opts.onloadstart) opts.onloadstart(response);
        if (opts.onprogress) opts.onprogress({ loaded: (r.text || '').length, total: (r.text || '').length });
      } catch (e) {}
      try { if (opts.onload) opts.onload(response); } catch (e) { bridge.log('GM_xmlhttpRequest onload error: ' + e); }
    }, 0);
    return handle;
  };
  window.GM = {
    getValue: window.GM_getValue, setValue: window.GM_setValue, deleteValue: window.GM_deleteValue,
    setClipboard: window.GM_setClipboard, xmlHttpRequest: window.GM_xmlhttpRequest,
    openInTab: window.GM_openInTab, registerMenuCommand: window.GM_registerMenuCommand,
    cookie: window.GM_cookie, addStyle: window.GM_addStyle, info: window.GM_info
  };
  bridge.log('GM shim ready');
})();
"""
}
