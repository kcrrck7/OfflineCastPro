package com.offlinecast.mobile

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Message
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.offlinecast.mobile.databinding.ActivityWebCastBinding
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList

class WebCastActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWebCastBinding
    private var desktopMode = true
    private var blockedAds = 0
    private val detectedStreams = CopyOnWriteArrayList<String>()
    private var tvIp = ""
    private var tvPort = 8090
    private var remoteClient: TvRemoteClient? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWebCastBinding.inflate(layoutInflater)
        setContentView(binding.root)

        tvIp = intent.getStringExtra("tv_ip") ?: ""
        tvPort = intent.getIntExtra("tv_port", 8090)
        if (tvIp.isNotEmpty()) remoteClient = TvRemoteClient(tvIp, tvPort)

        setupWebView()
        setupControls()
        binding.webView.loadUrl("https://www.youtube.com")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val ws = binding.webView.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.databaseEnabled = true
        ws.mediaPlaybackRequiresUserGesture = false
        ws.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        ws.useWideViewPort = true
        ws.loadWithOverviewMode = true
        ws.setSupportMultipleWindows(false)
        ws.javaScriptCanOpenWindowsAutomatically = false
        ws.userAgentString = AdBlocker.DESKTOP_USER_AGENT
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(binding.webView, true)

        binding.webView.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean = false
            override fun onPermissionRequest(request: PermissionRequest?) {
                val res = request?.resources ?: return
                val allowed = res.filter { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }.toTypedArray()
                if (allowed.isNotEmpty()) request.grant(allowed) else request.deny()
            }
        }

        binding.webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (AdBlocker.isAppRedirectScheme(url) || AdBlocker.isAdUrl(url)) {
                    blockedAds++; updateStatusText(); return true
                }
                return false
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url?.toString() ?: return super.shouldInterceptRequest(view, request)
                if (AdBlocker.isAdUrl(url)) {
                    blockedAds++; runOnUiThread { updateStatusText() }
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                val lower = url.lowercase()
                if ((lower.contains(".m3u8") || lower.contains(".mpd") || lower.contains(".mp4") || lower.contains(".webm")) &&
                    !lower.contains("preview") && !lower.contains("thumb") && !detectedStreams.contains(url)
                ) {
                    detectedStreams.add(0, url)
                    runOnUiThread { updateCastButtonLabel() }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                binding.etWebUrl.setText(url ?: "")
                updateCastButtonLabel()
                view?.evaluateJavascript(AdBlocker.COSMETIC_AD_HIDE_JS, null)
            }
        }
    }

    private fun setupControls() {
        binding.btnWebBack.setOnClickListener { if (binding.webView.canGoBack()) binding.webView.goBack() else finish() }
        binding.btnWebGo.setOnClickListener { loadFromInput() }
        binding.etWebUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) { loadFromInput(); true } else false
        }
        binding.btnBmYoutube.setOnClickListener { binding.webView.loadUrl("https://www.youtube.com") }
        binding.btnBmHotstar.setOnClickListener { binding.webView.loadUrl("https://www.hotstar.com/in") }
        binding.btnBmAha.setOnClickListener { binding.webView.loadUrl("https://www.aha.video") }
        binding.btnBmZee5.setOnClickListener { binding.webView.loadUrl("https://www.zee5.com") }

        binding.btnToggleDesktop.setOnClickListener {
            desktopMode = !desktopMode
            binding.webView.settings.userAgentString = if (desktopMode) AdBlocker.DESKTOP_USER_AGENT else WebSettings.getDefaultUserAgent(this)
            updateStatusText()
            binding.webView.reload()
        }

        binding.btnWebFullscreenTv.setOnClickListener {
            remoteClient?.let { c -> lifecycleScope.launch { c.sendCommand(JSONObject().put("action", "WEB_FULLSCREEN")) } }
        }

        binding.btnCastPageToTv.setOnClickListener {
            val client = remoteClient ?: run { Toast.makeText(this, "Connect to Android TV first", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            val url = binding.webView.url ?: return@setOnClickListener
            val cookies = CookieManager.getInstance().getCookie(url) ?: ""
            lifecycleScope.launch {
                client.sendCommand(JSONObject().put("action", "OPEN_WEB_URL").put("url", url).put("title", binding.webView.title ?: "WebCast").put("cookie", cookies))
                Toast.makeText(this@WebCastActivity, "Opened on Android TV (AdBlock + Desktop Mode)", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnCastDetectedStream.setOnClickListener {
            val client = remoteClient ?: run { Toast.makeText(this, "Connect to Android TV first", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            val currentUrl = binding.webView.url ?: ""
            val ytId = AdBlocker.extractYouTubeVideoId(currentUrl)
            if (ytId != null) {
                lifecycleScope.launch {
                    client.sendCommand(JSONObject().put("action", "PLAY_YOUTUBE").put("videoId", ytId).put("title", binding.webView.title ?: "YouTube"))
                    Toast.makeText(this@WebCastActivity, "Casting YouTube (AdBlock ON) to TV!", Toast.LENGTH_SHORT).show()
                }
                return@setOnClickListener
            }
            if (detectedStreams.isEmpty()) {
                val cookies = CookieManager.getInstance().getCookie(currentUrl) ?: ""
                lifecycleScope.launch {
                    client.sendCommand(JSONObject().put("action", "OPEN_WEB_URL").put("url", currentUrl).put("title", binding.webView.title ?: "WebCast").put("cookie", cookies))
                    Toast.makeText(this@WebCastActivity, "Opened on TV — tap 'TV Full' when video starts", Toast.LENGTH_SHORT).show()
                }
                return@setOnClickListener
            }
            val list = detectedStreams.take(10)
            val labels = list.map { u ->
                val tag = when { u.contains(".m3u8") -> "[HLS]"; u.contains(".mpd") -> "[DASH]"; else -> "[MP4]" }
                "$tag ${u.take(60)}..."
            }.toTypedArray()
            AlertDialog.Builder(this).setTitle("Cast Stream Directly to TV").setItems(labels) { _, idx ->
                val cookies = CookieManager.getInstance().getCookie(currentUrl) ?: ""
                lifecycleScope.launch {
                    client.sendCommand(JSONObject()
                        .put("action", "PLAY_WEB_STREAM")
                        .put("url", list[idx])
                        .put("title", binding.webView.title ?: "Web Stream")
                        .put("referer", currentUrl)
                        .put("userAgent", AdBlocker.DESKTOP_USER_AGENT)
                        .put("cookie", cookies))
                    Toast.makeText(this@WebCastActivity, "Casting stream to TV ExoPlayer!", Toast.LENGTH_SHORT).show()
                }
            }.show()
        }
    }

    private fun loadFromInput() {
        val raw = binding.etWebUrl.text.toString().trim()
        if (raw.isEmpty()) return
        val url = when {
            raw.startsWith("http://") || raw.startsWith("https://") -> raw
            raw.contains(".") && !raw.contains(" ") -> "https://$raw"
            else -> "https://www.google.com/search?q=${raw.replace(" ", "+")}"
        }
        detectedStreams.clear(); updateCastButtonLabel(); binding.webView.loadUrl(url)
    }

    private fun updateStatusText() {
        binding.tvAdBlockedCount.text = "AdBlock ON ($blockedAds) • Desktop ${if (desktopMode) "ON" else "OFF"}"
    }

    private fun updateCastButtonLabel() {
        val ytId = AdBlocker.extractYouTubeVideoId(binding.webView.url)
        if (ytId != null) {
            binding.tvDetectedCount.text = "YouTube Video Ready (AdBlock ON)"
            binding.btnCastDetectedStream.text = "Cast YouTube"
        } else if (detectedStreams.isNotEmpty()) {
            binding.tvDetectedCount.text = "Streams detected: ${detectedStreams.size}"
            binding.btnCastDetectedStream.text = "Cast Stream (${detectedStreams.size})"
        } else {
            binding.tvDetectedCount.text = "Browse & play any video, then Cast"
            binding.btnCastDetectedStream.text = "Cast Page"
        }
    }
}
