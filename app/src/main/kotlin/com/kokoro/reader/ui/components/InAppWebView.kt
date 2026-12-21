package com.kokoro.reader.ui.components

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Message
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.kokoro.reader.web.WebUrlSafety
import org.json.JSONTokener

/**
 * Holds a lazily-created WebView across temporary Clean <-> Web mode switches so scroll
 * position and navigation history remain intact without recreating or reloading on recomposition.
 * Destroyed explicitly in ReaderScreen's DisposableEffect when leaving the document.
 */
class WebViewSessionHolder(val initialUrl: String) {
    var webView: WebView? = null
    var lastUrl: String = initialUrl
    var hasLoadedInitial: Boolean = false
    var currentTitle: String = ""
    var canGoBack: Boolean = false
    var canGoForward: Boolean = false
    @Volatile var isCapturingSnapshot: Boolean = false
        private set

    fun destroy() {
        val wv = webView ?: return
        webView = null
        try {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.clearHistory()
            wv.removeAllViews()
            wv.destroy()
        } catch (_: Throwable) {}
    }

    /**
     * Captures a bounded (<= 2 MB) snapshot of the rendered DOM + rel="next"/"prev" hint
     * strictly on explicit user "Read aloud" action (no JS bridges exposed to web content).
     */
    fun captureRenderedSnapshot(callback: (html: String?, relNext: String?, relPrev: String?) -> Unit): Boolean {
        if (isCapturingSnapshot) return false
        val wv = webView ?: run {
            callback(null, null, null)
            return true
        }
        isCapturingSnapshot = true
        val script = """
            (function(){
              try {
                var html = document.documentElement ? document.documentElement.outerHTML : '';
                if (html.length > 2000000) {
                  var m = document.querySelector('article, main, [role="main"], .ltx_document');
                  html = m ? '<html><head>' + (document.head ? document.head.innerHTML : '') + '</head><body>' + m.outerHTML + '</body></html>' : html.substring(0, 2000000);
                }
                var nxt = document.querySelector('link[rel="next"], a[rel="next"]');
                var prv = document.querySelector('link[rel="prev"], a[rel="prev"]');
                return JSON.stringify({h: html, n: nxt ? nxt.href : '', p: prv ? prv.href : ''});
              } catch (e) {
                return '';
              }
            })();
        """.trimIndent()
        return try {
            wv.evaluateJavascript(script) { raw ->
                isCapturingSnapshot = false
                try {
                    if (raw.isNullOrBlank() || raw == "null") {
                        callback(null, null, null)
                        return@evaluateJavascript
                    }
                    val decoded = JSONTokener(raw).nextValue() as? String ?: run {
                        callback(null, null, null)
                        return@evaluateJavascript
                    }
                    val obj = org.json.JSONObject(decoded)
                    callback(
                        obj.optString("h").takeIf { it.isNotBlank() },
                        obj.optString("n").takeIf { it.isNotBlank() },
                        obj.optString("p").takeIf { it.isNotBlank() }
                    )
                } catch (_: Throwable) {
                    callback(null, null, null)
                }
            }
            true
        } catch (_: Throwable) {
            isCapturingSnapshot = false
            callback(null, null, null)
            true
        }
    }
}

/**
 * Safe, isolated in-app WebView for browsing original & multi-page articles inside Attention Reader.
 * - Zero native JavaScript bridges (no addJavascriptInterface)
 * - File/content/universal access disabled
 * - Certificate errors rejected (handler.cancel)
 * - Every navigation/redirect validated against unsafe schemes and private/local networks
 * - Popups and device permission requests blocked
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun InAppWebView(
    holder: WebViewSessionHolder,
    isNarratingDifferentPage: Boolean,
    narratingTitle: String,
    isReadAloudBusy: Boolean = false,
    onReadAloudAccepted: (String) -> Unit = {},
    onUrlChanged: (String) -> Unit,
    onReadAloudCurrentPage: (url: String, htmlSnapshot: String?, relNext: String?, relPrev: String?) -> Unit,
    onSwitchToClean: () -> Unit,
    modifier: Modifier = Modifier
) {
    var loadProgress by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(false) }
    var canGoBack by remember { mutableStateOf(holder.canGoBack) }
    var canGoForward by remember { mutableStateOf(holder.canGoForward) }
    var currentUrl by remember { mutableStateOf(holder.lastUrl) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var rendererCrashed by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .clipToBounds()
    ) {
        // Compact contextual web navigation strip (minimal height to maximize reading area)
        Surface(
            color = MaterialTheme.colorScheme.background,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 2.dp)
            ) {
                IconButton(
                    onClick = { holder.webView?.takeIf { it.canGoBack() }?.goBack() },
                    enabled = canGoBack,
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", modifier = Modifier.size(18.dp))
                }
                IconButton(
                    onClick = { holder.webView?.takeIf { it.canGoForward() }?.goForward() },
                    enabled = canGoForward,
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Forward", modifier = Modifier.size(18.dp))
                }
                IconButton(
                    onClick = {
                        loadError = null
                        holder.webView?.reload()
                    },
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = "Reload", modifier = Modifier.size(18.dp))
                }
                Text(
                    text = currentUrl.removePrefix("https://").removePrefix("http://").removePrefix("www."),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(horizontal = 6.dp)
                )
                Surface(
                    onClick = {
                        if (isReadAloudBusy || holder.isCapturingSnapshot) return@Surface
                        val targetUrl = holder.webView?.url ?: currentUrl
                        // Set busy immediately BEFORE async evaluateJavascript snapshot
                        onReadAloudAccepted(targetUrl)
                        holder.captureRenderedSnapshot { html, relNext, relPrev ->
                            onReadAloudCurrentPage(targetUrl, html, relNext, relPrev)
                        }
                    },
                    enabled = !isReadAloudBusy,
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Icon(
                            Icons.Default.GraphicEq,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = if (isReadAloudBusy) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            if (isReadAloudBusy) "Reading…" else "Read aloud",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isReadAloudBusy) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
                IconButton(
                    onClick = onSwitchToClean,
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(Icons.Default.Close, contentDescription = "Return to Clean view", modifier = Modifier.size(18.dp))
                }
            }
        }

        if (isLoading && loadProgress in 1..99) {
            LinearProgressIndicator(
                progress = { loadProgress / 100f },
                modifier = Modifier.fillMaxWidth().height(2.dp)
            )
        } else {
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
        }

        // Distinguish browsed page from actively narrated page
        if (isNarratingDifferentPage) {
            Surface(
                onClick = onSwitchToClean,
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "Playing: ${narratingTitle.ifBlank { "Active document" }}",
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "Clean view",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            when {
                rendererCrashed -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.fillMaxSize().padding(24.dp)
                    ) {
                        Text("Web renderer stopped unexpectedly.", style = MaterialTheme.typography.bodyMedium)
                        Spacer(modifier = Modifier.height(8.dp))
                        TextButton(onClick = {
                            holder.destroy()
                            rendererCrashed = false
                            holder.hasLoadedInitial = false
                        }) { Text("Reload page") }
                    }
                }
                loadError != null -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.fillMaxSize().padding(24.dp)
                    ) {
                        Text(loadError ?: "Failed to load webpage.", style = MaterialTheme.typography.bodyMedium)
                        Spacer(modifier = Modifier.height(8.dp))
                        Row {
                            TextButton(onClick = {
                                loadError = null
                                holder.webView?.reload()
                            }) { Text("Retry") }
                            TextButton(onClick = onSwitchToClean) { Text("Clean view") }
                        }
                    }
                }
                else -> {
                    AndroidView(
                        modifier = Modifier.fillMaxSize().clipToBounds(),
                        factory = { ctx ->
                            holder.webView?.also { existing ->
                                (existing.parent as? ViewGroup)?.removeView(existing)
                            } ?: WebView(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                settings.apply {
                                    javaScriptEnabled = true
                                    domStorageEnabled = true
                                    allowFileAccess = false
                                    allowContentAccess = false
                                    @Suppress("DEPRECATION")
                                    allowFileAccessFromFileURLs = false
                                    @Suppress("DEPRECATION")
                                    allowUniversalAccessFromFileURLs = false
                                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                    setSupportMultipleWindows(false)
                                    builtInZoomControls = true
                                    displayZoomControls = false
                                    useWideViewPort = true
                                    loadWithOverviewMode = true
                                    javaScriptCanOpenWindowsAutomatically = false
                                }
                                webChromeClient = object : WebChromeClient() {
                                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                        loadProgress = newProgress
                                    }

                                    override fun onReceivedTitle(view: WebView?, title: String?) {
                                        if (!title.isNullOrBlank()) holder.currentTitle = title
                                    }

                                    override fun onPermissionRequest(request: PermissionRequest?) {
                                        request?.deny()
                                    }

                                    override fun onCreateWindow(
                                        view: WebView?,
                                        isDialog: Boolean,
                                        isUserGesture: Boolean,
                                        resultMsg: Message?
                                    ): Boolean = false
                                }
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?
                                    ): Boolean {
                                        val nextUrl = request?.url?.toString() ?: return true
                                        return WebUrlSafety.normalizeAndValidateUrl(nextUrl).isFailure
                                    }

                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        isLoading = true
                                        loadError = null
                                        if (!url.isNullOrBlank()) {
                                            currentUrl = url
                                            holder.lastUrl = url
                                            onUrlChanged(url)
                                        }
                                        canGoBack = view?.canGoBack() == true
                                        canGoForward = view?.canGoForward() == true
                                        holder.canGoBack = canGoBack
                                        holder.canGoForward = canGoForward
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        isLoading = false
                                        if (!url.isNullOrBlank()) {
                                            currentUrl = url
                                            holder.lastUrl = url
                                            onUrlChanged(url)
                                        }
                                        canGoBack = view?.canGoBack() == true
                                        canGoForward = view?.canGoForward() == true
                                        holder.canGoBack = canGoBack
                                        holder.canGoForward = canGoForward
                                    }

                                    override fun onReceivedSslError(
                                        view: WebView?,
                                        handler: SslErrorHandler?,
                                        error: SslError?
                                    ) {
                                        handler?.cancel()
                                        loadError = "Connection failed certificate verification."
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?
                                    ) {
                                        if (request?.isForMainFrame == true) {
                                            loadError = "Unable to load webpage (${error?.description ?: "Network error"})."
                                            isLoading = false
                                        }
                                    }

                                    override fun onRenderProcessGone(
                                        view: WebView?,
                                        detail: RenderProcessGoneDetail?
                                    ): Boolean {
                                        rendererCrashed = true
                                        return true
                                    }
                                }
                                holder.webView = this
                                if (!holder.hasLoadedInitial) {
                                    holder.hasLoadedInitial = true
                                    val safeInitial = WebUrlSafety.normalizeAndValidateUrl(holder.initialUrl).getOrNull()
                                    if (safeInitial != null) {
                                        loadUrl(safeInitial)
                                    } else {
                                        loadError = "Invalid or unsafe webpage URL."
                                    }
                                }
                            }
                        }
                    )
                    if (isLoading && loadProgress < 35) {
                        val skel = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f)
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.background)
                                .padding(horizontal = 20.dp, vertical = 20.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = "Loading webpage…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.height(20.dp))
                            listOf(0.65f, 1.0f, 0.92f, 0.85f, 0.5f).forEach { frac ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(frac)
                                        .height(14.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(skel)
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}
