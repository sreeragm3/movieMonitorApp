package com.example.moviemonitor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

object WebViewPageFetcher {

    sealed class FetchResult {
        data class Success(val html: String, val title: String) : FetchResult()
        data class Error(val message: String, val isBlocked: Boolean = false) : FetchResult()
    }

    private const val DEFAULT_TIMEOUT_MS = 30_000L
    private const val INITIAL_SETTLE_DELAY_MS = 1_000L
    private const val POLL_INTERVAL_MS = 1_000L
    private const val MAX_SETTLE_ATTEMPTS = 12
    private const val MIN_BODY_TEXT_LENGTH = 200

    private val EXTRACT_DOM_SCRIPT = """
        (function() {
            var title = document.title || '';
            var clone = document.body ? document.body.cloneNode(true) : null;
            var textLen = 0;
            if (clone) {
                var els = clone.querySelectorAll('header, footer, nav, script, style, noscript, iframe');
                for (var i = 0; i < els.length; i++) {
                    els[i].remove();
                }
                textLen = (clone.innerText || '').trim().length;
            }
            var html = document.documentElement ? document.documentElement.outerHTML : '';
            return JSON.stringify({ title: title, textLen: textLen, html: html });
        })();
    """.trimIndent()

    suspend fun fetchPageHtml(
        context: Context,
        url: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): FetchResult {
        val result = withTimeoutOrNull(timeoutMs) {
            fetchWithWebView(context.applicationContext, url)
        }
        return result ?: FetchResult.Error("Timed out waiting for page to load.")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun fetchWithWebView(
        appContext: Context,
        url: String
    ): FetchResult = withContext(Dispatchers.Main) {
        val webView = try {
            WebView(appContext)
        } catch (t: Throwable) {
            return@withContext FetchResult.Error(
                "WebView unavailable on device: ${t.message ?: t.javaClass.simpleName}"
            )
        }

        val handler = Handler(Looper.getMainLooper())
        var activePoll: Runnable? = null

        try {
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(webView, true)

            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadsImagesAutomatically = false
                blockNetworkImage = true
                useWideViewPort = true
                loadWithOverviewMode = true
                cacheMode = WebSettings.LOAD_DEFAULT
                userAgentString = userAgentString
                    .replace("; wv)", ")")
                    .replace("; wv;", ";")
            }

            // Give offscreen WebView realistic mobile viewport dimensions
            webView.layout(0, 0, 1080, 1920)

            suspendCancellableCoroutine<FetchResult> { cont ->
                val completed = AtomicBoolean(false)
                var mainFrameHttpStatus: Int? = null
                var settleAttempts = 0

                fun finish(fetchResult: FetchResult) {
                    if (completed.compareAndSet(false, true)) {
                        activePoll?.let { handler.removeCallbacks(it) }
                        activePoll = null
                        if (cont.isActive) {
                            cont.resume(fetchResult)
                        }
                    }
                }

                fun scheduleInspection(delayMs: Long) {
                    activePoll?.let { handler.removeCallbacks(it) }
                    val runnable = Runnable {
                        if (completed.get()) return@Runnable
                        webView.evaluateJavascript(EXTRACT_DOM_SCRIPT) { raw ->
                            if (completed.get()) return@evaluateJavascript
                            val parsed = parseDomPayload(raw)
                            if (parsed == null) {
                                if (settleAttempts < MAX_SETTLE_ATTEMPTS) {
                                    settleAttempts++
                                    scheduleInspection(POLL_INTERVAL_MS)
                                } else {
                                    finish(FetchResult.Error("Failed to read page DOM from WebView."))
                                }
                                return@evaluateJavascript
                            }

                            val titleLower = parsed.title.lowercase()
                            val isChallenge = "just a moment" in titleLower ||
                                "checking your browser" in titleLower
                            val isBlockedPage = "attention required" in titleLower ||
                                "access denied" in titleLower ||
                                mainFrameHttpStatus == 403

                            if (isChallenge) {
                                if (settleAttempts < MAX_SETTLE_ATTEMPTS) {
                                    settleAttempts++
                                    scheduleInspection(POLL_INTERVAL_MS)
                                } else {
                                    finish(
                                        FetchResult.Error(
                                            "Blocked by Cloudflare challenge (${parsed.title}).",
                                            isBlocked = true
                                        )
                                    )
                                }
                                return@evaluateJavascript
                            }

                            if (isBlockedPage) {
                                val titleNote = if (parsed.title.isNotBlank()) " (${parsed.title})" else ""
                                finish(
                                    FetchResult.Error(
                                        "Access denied (403) by BookMyShow/Cloudflare$titleNote.",
                                        isBlocked = true
                                    )
                                )
                                return@evaluateJavascript
                            }

                            val status = mainFrameHttpStatus
                            if (status != null && status >= 400) {
                                finish(FetchResult.Error("HTTP $status (${parsed.title})."))
                                return@evaluateJavascript
                            }

                            if (parsed.textLen < MIN_BODY_TEXT_LENGTH) {
                                if (settleAttempts < 5) {
                                    settleAttempts++
                                    scheduleInspection(POLL_INTERVAL_MS)
                                } else {
                                    finish(
                                        FetchResult.Error(
                                            "Page content too short (${parsed.textLen} chars); may be blocked or still loading."
                                        )
                                    )
                                }
                                return@evaluateJavascript
                            }

                            finish(FetchResult.Success(html = parsed.html, title = parsed.title))
                        }
                    }
                    activePoll = runnable
                    handler.postDelayed(runnable, delayMs)
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val scheme = request?.url?.scheme?.lowercase()
                        return scheme != "http" && scheme != "https"
                    }

                    override fun onPageStarted(
                        view: WebView?,
                        startedUrl: String?,
                        favicon: Bitmap?
                    ) {
                        if (startedUrl != null && startedUrl != "about:blank") {
                            mainFrameHttpStatus = null
                            activePoll?.let { handler.removeCallbacks(it) }
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?
                    ) {
                        if (request?.isForMainFrame == true) {
                            mainFrameHttpStatus = errorResponse?.statusCode
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (request?.isForMainFrame == true) {
                            val code = error?.errorCode ?: -1
                            val desc = error?.description?.toString().orEmpty()
                            finish(FetchResult.Error("Network error ($code): $desc"))
                        }
                    }

                    override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                        if (finishedUrl == null || finishedUrl == "about:blank") return
                        settleAttempts = 0
                        scheduleInspection(INITIAL_SETTLE_DELAY_MS)
                    }
                }

                cont.invokeOnCancellation {
                    completed.set(true)
                    activePoll?.let { handler.removeCallbacks(it) }
                    activePoll = null
                }

                webView.loadUrl(url)
            }
        } finally {
            withContext(NonCancellable) {
                activePoll?.let { handler.removeCallbacks(it) }
                activePoll = null
                CookieManager.getInstance().flush()
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.clearHistory()
                webView.removeAllViews()
                webView.destroy()
            }
        }
    }

    private data class DomPayload(
        val title: String,
        val textLen: Int,
        val html: String
    )

    private fun parseDomPayload(raw: String?): DomPayload? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            val jsonString = JSONTokener(raw).nextValue() as? String ?: return null
            val obj = JSONObject(jsonString)
            DomPayload(
                title = obj.optString("title", ""),
                textLen = obj.optInt("textLen", 0),
                html = obj.optString("html", "")
            )
        } catch (_: Exception) {
            null
        }
    }
}
