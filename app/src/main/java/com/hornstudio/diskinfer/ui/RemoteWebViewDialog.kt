package com.hornstudio.diskinfer.ui
import com.hornstudio.diskinfer.i18n.Tr

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.util.Log
import androidx.compose.foundation.clickable
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray

/**
 * Generic netdisk/WebDAV page helper.
 *
 * It does NOT bypass logins: the user logs in inside this WebView, scrolls to
 * load the folder, then taps "扫描页面直链". The injected JS only inspects the
 * rendered page and the resource timing entries, then returns candidate URLs.
 * Provider-specific adapters can be added later without changing the mount
 * pipeline.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun RemoteWebViewDialog(
    onDismiss: () -> Unit,
    onPickUrl: (String) -> Unit,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    var fullscreen by remember { mutableStateOf(false) }
    var previousOrientation by remember { mutableStateOf(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) }
    var address by remember { mutableStateOf("") }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var status by remember {
        mutableStateOf("脚本已内置；首次使用可能需要按脚本提示完成激活/设置。登录网盘后打开包含 manifest/gguf 的目录，再扫描。")
    }
    var links by remember { mutableStateOf<List<String>>(emptyList()) }

    fun enterFullscreen() {
        val act = activity ?: return
        previousOrientation = act.requestedOrientation
        act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val window = act.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        fullscreen = true
    }

    fun exitFullscreen() {
        val act = activity ?: return
        act.requestedOrientation = previousOrientation
        val window = act.window
        WindowCompat.setDecorFitsSystemWindows(window, true)
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        fullscreen = false
    }

    LaunchedEffect(fullscreen) {
        if (fullscreen) {
            val act = activity ?: return@LaunchedEffect
            val window = act.window
            WindowCompat.setDecorFitsSystemWindows(window, false)
            WindowInsetsControllerCompat(window, window.decorView).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }
    BackHandler(enabled = fullscreen) { exitFullscreen() }
    DisposableEffect(Unit) {
        onDispose { if (fullscreen) exitFullscreen() }
    }

    fun extract() {
        val wv = webView
        if (wv == null) {
            status = "页面还没加载"
            return
        }
        val js = """
            (() => {
              const out = [];
              const seen = new Set();
              const add = (u) => {
                try {
                  const a = new URL(u, location.href).href;
                  if (seen.has(a)) return;
                  if (!/\.(gguf|json|bin|safetensors|zip)(\?|$)/i.test(a) &&
                      !/download|direct|filedown|manifest/i.test(a)) return;
                  seen.add(a); out.push(a);
                } catch (e) {}
              };
              document.querySelectorAll('a[href]').forEach(a => add(a.href));
              document.querySelectorAll('[data-url],[data-href]').forEach(e => {
                add(e.getAttribute('data-url') || e.getAttribute('data-href') || '');
              });
              document.querySelectorAll('*').forEach(e => {
                if (e.src) add(e.src);
                if (e.href) add(e.href);
              });
              try { performance.getEntriesByType('resource').forEach(e => add(e.name)); } catch (e) {}
              return JSON.stringify(out.slice(0, 80));
            })()
        """.trimIndent()
        wv.evaluateJavascript(js) { raw ->
            runCatching {
                val decoded = if (raw.length >= 2 && raw.startsWith("\"")) {
                    org.json.JSONTokener(raw).nextValue() as String
                } else raw
                val arr = JSONArray(decoded)
                val list = ArrayList<String>()
                for (i in 0 until arr.length()) list.add(arr.optString(i))
                links = list
                status = if (list.isEmpty()) {
                    "没扫描到候选链接；请确认目录已渲染，或直接复制下载直链。"
                } else {
                    "扫描到 ${list.size} 个候选链接，点选后填入/挂载。"
                }
            }.onFailure { status = "扫描失败：${it.message}" }
        }
    }

    Dialog(
        onDismissRequest = {
            if (fullscreen) exitFullscreen()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                if (!fullscreen) {
                Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = address,
                            onValueChange = { address = it },
                            label = { Text(Tr.ui("网盘/WebDAV 页面地址")) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            onClick = {
                                val u = address.trim()
                                if (u.startsWith("http://") || u.startsWith("https://")) {
                                    webView?.loadUrl(u)
                                    status = "正在加载…登录后打开目录再扫描。"
                                } else {
                                    status = "请输入 http(s) 地址"
                                }
                            },
                        ) { Text(Tr.ui("打开")) }
                        OutlinedButton(onClick = { if (fullscreen) exitFullscreen() else enterFullscreen() }) {
                            Text(if (fullscreen) Tr.ui("退出全屏") else Tr.ui("全屏"))
                        }
                    }
                    }
                if (!fullscreen) {
                Spacer(Modifier.height(6.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(RemoteUserscript.quickSites) { (label, url) ->
                        FilterChip(
                            selected = address.startsWith(url.substringBeforeLast('/')),
                            onClick = {
                                address = url
                                webView?.loadUrl(url)
                                status = "正在打开 $label…登录后脚本会自动注入"
                            },
                            label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                        )
                    }
                }
                }
                Spacer(Modifier.height(8.dp))
                AndroidView(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.mixedContentMode =
                                android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            // WebView uses a hardware surface inside a full-screen
                            // Compose Dialog and can draw over the URL row; software
                            // layer keeps it clipped to the AndroidView bounds.
                            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
                            RemoteUserscript.attach(
                                this,
                                ctx,
                                onOpen = { u -> onPickUrl(u) },
                                onToast = { msg -> status = msg },
                            )
                            webChromeClient = object : WebChromeClient() {
                                override fun onConsoleMessage(msg: android.webkit.ConsoleMessage?): Boolean {
                                    if (msg != null) Log.d("HornWebView", "${msg.message()} @${msg.sourceId()}:${msg.lineNumber()}")
                                    return true
                                }
                            }
                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    if (url != null && address.isBlank()) address = url
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    if (view == null || url == null) return
                                    if (RemoteUserscript.isProvider(url)) {
                                        status = "网盘页面已加载，正在注入下载助手…"
                                        // document-idle equivalent: give the SPA a moment
                                        view.postDelayed({
                                            runCatching {
                                                RemoteUserscript.inject(view, view.context)
                                                status = "下载助手已注入；见页面里的「下载助手」按钮/菜单"
                                            }.onFailure {
                                                status = "脚本注入失败：${it.message}"
                                            }
                                        }, 400)
                                    } else {
                                        status = "页面已加载；可登录后扫描直链。"
                                    }
                                }
                            }
                            webView = this
                        }
                    },
                )
                Spacer(Modifier.height(8.dp))
                if (fullscreen) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        OutlinedButton(onClick = { exitFullscreen() }) { Text(Tr.ui("退出全屏")) }
                    }
                }
                if (!fullscreen) {
                Text(status, style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { extract() }) { Text(Tr.ui("扫描页面直链")) }
                    OutlinedButton(onClick = onDismiss) { Text(Tr.ui("关闭")) }
                }
                if (links.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    ) {
                        LazyColumn(Modifier.height(180.dp).fillMaxWidth()) {
                            items(links) { link ->
                                Text(
                                    text = link,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onPickUrl(link) }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                )
                            }
                        }
                    }
                }
                }
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            runCatching { webView?.destroy() }
            webView = null
        }
    }
}

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}
