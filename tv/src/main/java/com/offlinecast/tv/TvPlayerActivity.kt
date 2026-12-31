package com.offlinecast.tv

import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.view.KeyEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import coil.load
import com.offlinecast.tv.databinding.ActivityTvPlayerBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(UnstableApi::class)
class TvPlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTvPlayerBinding
    private lateinit var videoPlayer: ExoPlayer
    private lateinit var bgMusicPlayer: ExoPlayer
    private lateinit var trackSelector: DefaultTrackSelector
    private lateinit var server: TvServer

    private var slideshowJob: Job? = null
    private var overlayHideJob: Job? = null
    private var uiTickerJob: Job? = null
    private var retryJob: Job? = null
    private var photoUrls = listOf<String>()
    private var currentPhotoIndex = 0
    private var slideIntervalMs = 5000L
    private var bgMusicEnabled = true
    private var currentTitle = ""
    private var currentRotationDeg = 0
    private var lastVideoUrl: String? = null
    private var lastSafePositionMs = 0L
    private var mode = "IDLE"
    private var activeResLabel = "Auto Max"

    private data class TrackOption(val groupIdx: Int, val trackIdx: Int, val label: String, val selected: Boolean, val supported: Boolean)
    private val audioTrackOptions = mutableListOf<TrackOption>()
    private val subtitleTrackOptions = mutableListOf<TrackOption>()

    private val adHosts = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "popads.net", "propellerads.com", "taboola.com", "outbrain.com",
        "adsterra.com", "imasdk.googleapis.com", "moatads.com", "branch.io",
        "/pagead/", "/api/stats/ads", "/ptracking", "/youtubei/v1/player/ad_break"
    )
    private val desktopUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTvPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        activeResLabel = preferMaxTvDisplayMode()

        trackSelector = DefaultTrackSelector(this).apply {
            setParameters(
                buildUponParameters()
                    .setAllowVideoMixedMimeTypeAdaptiveness(true)
                    .setAllowAudioMixedMimeTypeAdaptiveness(true)
                    .setAllowAudioMixedSampleRateAdaptiveness(true)
                    .setAllowAudioMixedChannelCountAdaptiveness(true)
                    .setExceedAudioConstraintsIfNecessary(true)
            )
        }

        val httpFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(15_000).setReadTimeoutMs(60_000).setAllowCrossProtocolRedirects(true)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 45_000, 1_500, 2_500)
            .setTargetBufferBytes(64 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        videoPlayer = ExoPlayer.Builder(this, DefaultRenderersFactory(this).setEnableDecoderFallback(true))
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setLoadControl(loadControl)
            .build()

        bgMusicPlayer = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .build().apply { repeatMode = Player.REPEAT_MODE_ONE }

        binding.playerView.player = videoPlayer
        videoPlayer.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) { refreshTrackLists(tracks) }
            override fun onPlaybackStateChanged(playbackState: Int) { if (playbackState == Player.STATE_READY) refreshTrackLists(videoPlayer.currentTracks) }
            override fun onPlayerError(error: PlaybackException) {
                val url = lastVideoUrl ?: return
                val resumePos = lastSafePositionMs.coerceAtLeast(videoPlayer.currentPosition)
                retryJob?.cancel()
                retryJob = lifecycleScope.launch {
                    delay(2000)
                    if (mode == "VIDEO") {
                        videoPlayer.setMediaItem(MediaItem.fromUri(url)); videoPlayer.prepare()
                        if (resumePos > 0L) videoPlayer.seekTo(resumePos)
                        videoPlayer.play()
                    }
                }
            }
        })

        setupTvWebView()
        binding.tvIpAddress.text = "TV IP: ${getLocalIp() ?: "Check Wi-Fi / Hotspot"}   •   Port: 8090"
        binding.tvDisplayModeBadge.text = "Output: $activeResLabel • Universal TV Receiver"
        binding.tvOverlayResBadge.text = activeResLabel

        setupTvOverlayButtons()
        startTvTimelineTicker()

        server = TvServer("Android TV (${Build.MODEL})", { activeResLabel }, { executeOnMainSync(it) })
        lifecycleScope.launch(Dispatchers.IO) { server.startDiscoveryResponder() }
        lifecycleScope.launch(Dispatchers.IO) { server.startCommandServer() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupTvWebView() {
        val ws = binding.tvWebView.settings
        ws.javaScriptEnabled = true; ws.domStorageEnabled = true; ws.databaseEnabled = true
        ws.mediaPlaybackRequiresUserGesture = false
        ws.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        ws.userAgentString = desktopUa; ws.setSupportMultipleWindows(false)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(binding.tvWebView, true)

        binding.tvWebView.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(v: WebView?, d: Boolean, u: Boolean, m: Message?): Boolean = false
            override fun onPermissionRequest(request: PermissionRequest?) {
                val res = request?.resources ?: return
                val allowed = res.filter { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }.toTypedArray()
                if (allowed.isNotEmpty()) request.grant(allowed) else request.deny()
            }
        }
        binding.tvWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
                val u = req?.url?.toString()?.lowercase() ?: return false
                if (u.startsWith("intent://") || u.startsWith("market://") || u.startsWith("hotstar://") ||
                    u.startsWith("jiohotstar://") || u.startsWith("aha://") || u.startsWith("sonyliv://") ||
                    u.startsWith("zee5://") || u.contains("play.google.com/store/apps")
                ) return true
                return adHosts.any { u.contains(it) }
            }
            override fun shouldInterceptRequest(v: WebView?, req: WebResourceRequest?): WebResourceResponse? {
                val u = req?.url?.toString()?.lowercase() ?: return super.shouldInterceptRequest(v, req)
                if (adHosts.any { u.contains(it) }) return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                return super.shouldInterceptRequest(v, req)
            }
            override fun onPageFinished(v: WebView?, url: String?) {
                super.onPageFinished(v, url)
                val hideJs = "(function(){var s=document.createElement('style');s.innerHTML=" +
                    "'iframe[src*=ads],div[id*=google_ads],div[class*=ad-banner],div[class*=app-install]," +
                    "div[class*=open-in-app],.smartbanner,.download-app-banner," +
                    "ytd-ad-slot-renderer,ytd-promoted-sparkles-web-renderer,.ytp-ad-overlay-container,#masthead-ad{display:none!important;}';" +
                    "document.head.appendChild(s);" +
                    "if(location.hostname.indexOf('youtube.com')!==-1&&!window.__ocYtAdGuard){window.__ocYtAdGuard=true;" +
                    "function killYtAds(){try{" +
                    "document.querySelectorAll('ytd-ad-slot-renderer,ytd-promoted-sparkles-web-renderer,#player-ads,.ytp-ad-module,.ytp-ad-overlay-container').forEach(function(e){e.style.display='none';});" +
                    "var skip=document.querySelector('.ytp-skip-ad-button,.ytp-ad-skip-button,.ytp-ad-skip-button-modern');" +
                    "if(skip)skip.click();" +
                    "var p=document.querySelector('.html5-video-player');var v=document.querySelector('video');" +
                    "if(p&&(p.classList.contains('ad-showing')||p.classList.contains('ad-interrupting'))&&v){" +
                    "v.muted=true;if(isFinite(v.duration)&&v.duration>0)v.currentTime=v.duration;v.playbackRate=16;}" +
                    "else if(v&&v.playbackRate===16){v.playbackRate=1;v.muted=false;}" +
                    "}catch(e){}}" +
                    "setInterval(killYtAds,250);" +
                    "try{new MutationObserver(killYtAds).observe(document.documentElement,{childList:true,subtree:true});}catch(e){}" +
                    "}})();"
                v?.evaluateJavascript(hideJs, null)
            }
        }
    }

    private fun executeOnMainSync(cmd: JSONObject): JSONObject {
        var result = JSONObject()
        val latch = CountDownLatch(1)
        runOnUiThread { try { handleCommand(cmd); result = buildStatusJson() } finally { latch.countDown() } }
        latch.await(2, TimeUnit.SECONDS)
        return result
    }

    override fun onDestroy() {
        super.onDestroy()
        slideshowJob?.cancel(); overlayHideJob?.cancel(); uiTickerJob?.cancel(); retryJob?.cancel()
        server.stop(); videoPlayer.release(); bgMusicPlayer.release()
    }

    private fun applyRotation(degrees: Int) {
        currentRotationDeg = ((degrees % 360) + 360) % 360
        val rotF = currentRotationDeg.toFloat()
        val isQuarterTurn = (currentRotationDeg == 90 || currentRotationDeg == 270)
        val scale = if (isQuarterTurn) {
            val w = binding.playerView.width.toFloat().takeIf { it > 0f } ?: 16f
            val h = binding.playerView.height.toFloat().takeIf { it > 0f } ?: 9f
            minOf(w, h) / maxOf(w, h)
        } else 1.0f

        val targetVideoView = binding.playerView.videoSurfaceView ?: binding.playerView
        targetVideoView.rotation = rotF
        targetVideoView.scaleX = scale
        targetVideoView.scaleY = scale

        binding.ivSlideshow.rotation = rotF
        binding.ivSlideshow.scaleX = scale
        binding.ivSlideshow.scaleY = scale
        binding.btnTvRotate.text = "Rot $currentRotationDeg°"
    }

    private fun setupTvOverlayButtons() {
        binding.btnTvPlayPause.setOnClickListener { togglePlayPause(); resetOverlayTimer() }
        binding.btnTvBack10.setOnClickListener { seekRelative(-10_000L); resetOverlayTimer() }
        binding.btnTvFwd10.setOnClickListener { seekRelative(10_000L); resetOverlayTimer() }
        binding.btnTvAudio.setOnClickListener { refreshTrackLists(videoPlayer.currentTracks); showAudioTrackDialogOnTv() }
        binding.btnTvSubtitle.setOnClickListener { refreshTrackLists(videoPlayer.currentTracks); showSubtitleDialogOnTv() }
        binding.btnTvRotate.setOnClickListener { applyRotation(currentRotationDeg + 90); resetOverlayTimer() }
        binding.btnTvSpeed.setOnClickListener { cycleSpeed(); resetOverlayTimer() }
        binding.btnTvRatio.setOnClickListener { cycleAspectRatio(); resetOverlayTimer() }
        binding.btnTvPrevPhoto.setOnClickListener {
            if (photoUrls.isNotEmpty()) { currentPhotoIndex = (currentPhotoIndex - 1 + photoUrls.size) % photoUrls.size; showCurrentPhoto() }
            resetOverlayTimer()
        }
        binding.btnTvNextPhoto.setOnClickListener {
            if (photoUrls.isNotEmpty()) { currentPhotoIndex = (currentPhotoIndex + 1) % photoUrls.size; showCurrentPhoto() }
            resetOverlayTimer()
        }
        binding.btnTvSlideInterval.setOnClickListener {
            val labels = arrayOf("3 sec", "5 sec", "8 sec", "10 sec", "15 sec")
            val vals = longArrayOf(3000L, 5000L, 8000L, 10000L, 15000L)
            AlertDialog.Builder(this).setTitle("Slideshow Speed").setItems(labels) { _, idx ->
                slideIntervalMs = vals[idx]; binding.btnTvSlideInterval.text = "${vals[idx] / 1000}s"; resetOverlayTimer()
            }.show()
        }
        binding.btnTvBgMusic.setOnClickListener {
            bgMusicEnabled = !bgMusicEnabled
            binding.btnTvBgMusic.text = if (bgMusicEnabled) "BG: ON" else "BG: OFF"
            updateBgMusicState(); resetOverlayTimer()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && (mode == "VIDEO" || mode == "SLIDESHOW")) {
            val visible = binding.tvControlOverlay.visibility == View.VISIBLE
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> if (visible) { binding.tvControlOverlay.visibility = View.GONE; return true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (!visible) { showOverlayAndFocus(); return true }
                    resetOverlayTimer()
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (!visible) {
                        if (mode == "VIDEO") seekRelative(-10_000L)
                        else if (photoUrls.isNotEmpty()) { currentPhotoIndex = (currentPhotoIndex - 1 + photoUrls.size) % photoUrls.size; showCurrentPhoto() }
                        showOverlayAndFocus(); return true
                    }
                    if (binding.tvSeekBar.isFocused && mode == "VIDEO") { seekRelative(-15_000L); resetOverlayTimer(); return true }
                    resetOverlayTimer()
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (!visible) {
                        if (mode == "VIDEO") seekRelative(10_000L)
                        else if (photoUrls.isNotEmpty()) { currentPhotoIndex = (currentPhotoIndex + 1) % photoUrls.size; showCurrentPhoto() }
                        showOverlayAndFocus(); return true
                    }
                    if (binding.tvSeekBar.isFocused && mode == "VIDEO") { seekRelative(15_000L); resetOverlayTimer(); return true }
                    resetOverlayTimer()
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlayPause(); showOverlayAndFocus(); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun showOverlayAndFocus() {
        val isVideo = (mode == "VIDEO")
        val isSlide = (mode == "SLIDESHOW")
        binding.tvSeekBar.visibility = if (isVideo) View.VISIBLE else View.GONE
        binding.tvCurTime.visibility = if (isVideo) View.VISIBLE else View.GONE
        binding.tvTotalTime.visibility = if (isVideo) View.VISIBLE else View.GONE
        binding.btnTvBack10.visibility = if (isVideo) View.VISIBLE else View.GONE
        binding.btnTvFwd10.visibility = if (isVideo) View.VISIBLE else View.GONE
        binding.btnTvAudio.visibility = if (isVideo) View.VISIBLE else View.GONE
        binding.btnTvSubtitle.visibility = if (isVideo) View.VISIBLE else View.GONE
        binding.btnTvSpeed.visibility = if (isVideo) View.VISIBLE else View.GONE
        binding.btnTvRatio.visibility = if (isVideo) View.VISIBLE else View.GONE
        binding.btnTvRotate.visibility = View.VISIBLE
        binding.btnTvPrevPhoto.visibility = if (isSlide) View.VISIBLE else View.GONE
        binding.btnTvNextPhoto.visibility = if (isSlide) View.VISIBLE else View.GONE
        binding.btnTvSlideInterval.visibility = if (isSlide) View.VISIBLE else View.GONE
        binding.btnTvBgMusic.visibility = if (isSlide) View.VISIBLE else View.GONE
        binding.tvOverlayTitle.text = if (isSlide && photoUrls.isNotEmpty()) "$currentTitle • Photo ${currentPhotoIndex + 1}/${photoUrls.size}" else currentTitle
        binding.tvOverlayResBadge.text = activeResLabel
        binding.tvControlOverlay.visibility = View.VISIBLE
        binding.btnTvPlayPause.post { binding.btnTvPlayPause.requestFocus() }
        resetOverlayTimer()
    }

    private fun resetOverlayTimer() {
        overlayHideJob?.cancel()
        overlayHideJob = lifecycleScope.launch { delay(7000); binding.tvControlOverlay.visibility = View.GONE }
    }

    private fun startTvTimelineTicker() {
        uiTickerJob = lifecycleScope.launch {
            while (isActive) {
                if (mode == "VIDEO" && videoPlayer.duration > 0) {
                    val pos = videoPlayer.currentPosition
                    if (pos > 0) lastSafePositionMs = pos
                    val dur = videoPlayer.duration
                    binding.tvSeekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
                    binding.tvCurTime.text = formatTime(pos)
                    binding.tvTotalTime.text = formatTime(dur)
                }
                delay(500)
            }
        }
    }

    private fun handleCommand(cmd: JSONObject) {
        when (cmd.optString("action")) {
            "CONNECT_PHONE" -> {
                val phone = cmd.optString("phoneName", "Mobile Remote")
                binding.tvConnectedBanner.text = "● Display Connected: $phone"
                binding.tvConnectedBanner.visibility = View.VISIBLE
                Toast.makeText(this, "Display Connected: $phone", Toast.LENGTH_SHORT).show()
            }
            "PLAY_VIDEO" -> {
                startVideoPlayback(cmd.optString("url"), cmd.optString("title", "Video"), cmd.optDouble("speed", 1.0).toFloat(), cmd.optString("aspectRatio", "FIT"), emptyMap())
                applyRotation(cmd.optInt("rotation", 0))
            }
            "PLAY_WEB_STREAM" -> {
                val headers = mutableMapOf<String, String>()
                cmd.optString("referer").takeIf { it.isNotEmpty() }?.let { headers["Referer"] = it }
                cmd.optString("userAgent").takeIf { it.isNotEmpty() }?.let { headers["User-Agent"] = it }
                cmd.optString("cookie").takeIf { it.isNotEmpty() }?.let { headers["Cookie"] = it }
                startVideoPlayback(cmd.optString("url"), cmd.optString("title", "Web Stream"), 1.0f, "FIT", headers)
            }
            "PLAY_YOUTUBE" -> {
                retryJob?.cancel(); slideshowJob?.cancel(); videoPlayer.pause(); bgMusicPlayer.pause()
                mode = "WEB"; val vidId = cmd.optString("videoId"); currentTitle = cmd.optString("title", "YouTube")
                binding.idleOverlay.visibility = View.GONE; binding.playerView.visibility = View.GONE
                binding.ivSlideshow.visibility = View.GONE; binding.tvControlOverlay.visibility = View.GONE
                binding.tvWebView.visibility = View.VISIBLE
                binding.tvWebView.loadUrl("https://www.youtube-nocookie.com/embed/$vidId?autoplay=1&rel=0&modestbranding=1&playsinline=1&fs=1")
            }
            "WEB_FULLSCREEN" -> if (mode == "WEB") {
                val fsJs = "(function(){var v=document.querySelector('video');if(v){" +
                    "v.style.position='fixed';v.style.top='0';v.style.left='0';v.style.width='100vw';v.style.height='100vh';" +
                    "v.style.zIndex='2147483647';v.style.background='#000';v.play();" +
                    "var b=document.querySelector('.ytp-fullscreen-button,[aria-label*=Fullscreen],[title*=Fullscreen]');if(b)b.click();" +
                    "}})();"
                binding.tvWebView.evaluateJavascript(fsJs, null)
            }
            "OPEN_WEB_URL" -> {
                retryJob?.cancel(); slideshowJob?.cancel(); videoPlayer.pause(); bgMusicPlayer.pause()
                mode = "WEB"; currentTitle = cmd.optString("title", "WebCast")
                binding.idleOverlay.visibility = View.GONE; binding.playerView.visibility = View.GONE
                binding.ivSlideshow.visibility = View.GONE; binding.tvControlOverlay.visibility = View.GONE
                binding.tvWebView.visibility = View.VISIBLE
                val targetUrl = cmd.optString("url")
                val cookieStr = cmd.optString("cookie", "")
                if (cookieStr.isNotEmpty() && targetUrl.isNotEmpty()) {
                    val cm = CookieManager.getInstance()
                    cookieStr.split(";").forEach { it.trim().takeIf { s -> s.isNotEmpty() }?.let { s -> cm.setCookie(targetUrl, s) } }
                    cm.flush()
                }
                binding.tvWebView.loadUrl(targetUrl)
            }
            "PLAY_SLIDESHOW" -> {
                retryJob?.cancel(); videoPlayer.pause(); binding.tvWebView.visibility = View.GONE
                mode = "SLIDESHOW"
                val arr = cmd.optJSONArray("urls")
                photoUrls = if (arr != null) (0 until arr.length()).map { arr.getString(it) } else emptyList()
                currentPhotoIndex = 0; slideIntervalMs = cmd.optLong("intervalMs", 5000L)
                currentTitle = "Photo Slideshow (${photoUrls.size})"
                binding.idleOverlay.visibility = View.GONE; binding.playerView.visibility = View.GONE
                binding.ivSlideshow.visibility = View.VISIBLE
                applyRotation(cmd.optInt("rotation", 0))
                cmd.optString("bgMusicUrl").takeIf { it.isNotEmpty() }?.let {
                    bgMusicPlayer.setMediaItem(MediaItem.fromUri(it)); bgMusicPlayer.prepare(); bgMusicEnabled = true; bgMusicPlayer.play()
                }
                startSlideshowLoop(); showOverlayAndFocus()
            }
            "SET_ROTATION" -> applyRotation(cmd.optInt("degrees", 0))
            "SET_BG_MUSIC" -> cmd.optString("url").takeIf { it.isNotEmpty() }?.let {
                bgMusicPlayer.setMediaItem(MediaItem.fromUri(it)); bgMusicPlayer.prepare()
                bgMusicEnabled = cmd.optBoolean("enabled", true); updateBgMusicState()
            }
            "TOGGLE_BG_MUSIC" -> { bgMusicEnabled = cmd.optBoolean("enabled", !bgMusicEnabled); updateBgMusicState() }
            "SET_SLIDE_INTERVAL" -> slideIntervalMs = cmd.optLong("intervalMs", 5000L).coerceAtLeast(2000L)
            "TOGGLE_PLAY_PAUSE" -> togglePlayPause()
            "SEEK_TO" -> if (mode == "VIDEO") { val t = cmd.optLong("positionMs", 0L).coerceAtLeast(0L); lastSafePositionMs = t; videoPlayer.seekTo(t) }
            "SEEK_RELATIVE" -> seekRelative(cmd.optLong("deltaMs", 0L))
            "NEXT" -> if (mode == "SLIDESHOW" && photoUrls.isNotEmpty()) { currentPhotoIndex = (currentPhotoIndex + 1) % photoUrls.size; showCurrentPhoto() }
            "PREV" -> if (mode == "SLIDESHOW" && photoUrls.isNotEmpty()) { currentPhotoIndex = (currentPhotoIndex - 1 + photoUrls.size) % photoUrls.size; showCurrentPhoto() }
            "SET_AUDIO_TRACK" -> selectAudioTrack(cmd.optInt("index", -1))
            "SET_SUBTITLE_TRACK" -> selectSubtitleTrack(cmd.optInt("index", -1))
            "SET_SPEED" -> { val s = cmd.optDouble("speed", 1.0).toFloat(); videoPlayer.playbackParameters = PlaybackParameters(s); binding.btnTvSpeed.text = "${s}x" }
            "SET_ASPECT_RATIO" -> applyAspectRatio(cmd.optString("mode", "FIT"))
            "SET_VOLUME" -> { val v = cmd.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1f); videoPlayer.volume = v; bgMusicPlayer.volume = v }
            "STOP" -> stopAll()
        }
    }

    private fun startVideoPlayback(url: String, title: String, speed: Float, aspect: String, headers: Map<String, String>) {
        retryJob?.cancel(); slideshowJob?.cancel(); bgMusicPlayer.pause(); binding.tvWebView.visibility = View.GONE
        mode = "VIDEO"; currentTitle = title
        binding.idleOverlay.visibility = View.GONE; binding.ivSlideshow.visibility = View.GONE; binding.playerView.visibility = View.VISIBLE
        val httpFactory = DefaultHttpDataSource.Factory().setConnectTimeoutMs(15_000).setReadTimeoutMs(60_000)
            .setAllowCrossProtocolRedirects(true).apply { if (headers.isNotEmpty()) setDefaultRequestProperties(headers) }
        videoPlayer.trackSelectionParameters = TrackSelectionParameters.Builder(this).build()
        lastVideoUrl = url; lastSafePositionMs = 0L
        videoPlayer.setMediaSource(DefaultMediaSourceFactory(httpFactory).createMediaSource(MediaItem.fromUri(url)))
        videoPlayer.playbackParameters = PlaybackParameters(speed)
        applyAspectRatio(aspect); videoPlayer.prepare(); videoPlayer.play(); showOverlayAndFocus()
    }

    private fun seekRelative(deltaMs: Long) {
        if (mode == "VIDEO") {
            val dur = videoPlayer.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
            val target = (videoPlayer.currentPosition + deltaMs).coerceIn(0L, dur)
            lastSafePositionMs = target; videoPlayer.seekTo(target)
        } else if (mode == "WEB") {
            val sec = deltaMs / 1000.0
            binding.tvWebView.evaluateJavascript("(function(){var v=document.querySelector('video');if(v){v.currentTime=Math.max(0,v.currentTime+($sec));}})();", null)
        }
    }

    private fun startSlideshowLoop() {
        slideshowJob?.cancel()
        slideshowJob = lifecycleScope.launch {
            while (isActive && photoUrls.isNotEmpty()) { showCurrentPhoto(); delay(slideIntervalMs); currentPhotoIndex = (currentPhotoIndex + 1) % photoUrls.size }
        }
    }

    private fun showCurrentPhoto() {
        if (photoUrls.isEmpty()) return
        binding.ivSlideshow.load(photoUrls[currentPhotoIndex]) { crossfade(true); crossfade(500) }
    }

    private fun togglePlayPause() {
        when (mode) {
            "VIDEO" -> if (videoPlayer.isPlaying) videoPlayer.pause() else videoPlayer.play()
            "SLIDESHOW" -> {
                if (slideshowJob?.isActive == true) { slideshowJob?.cancel(); bgMusicPlayer.pause() }
                else { startSlideshowLoop(); if (bgMusicEnabled) bgMusicPlayer.play() }
            }
            "WEB" -> binding.tvWebView.evaluateJavascript("(function(){var v=document.querySelector('video');if(v){if(v.paused)v.play();else v.pause();}})();", null)
        }
    }

    private fun updateBgMusicState() { if (bgMusicEnabled && mode == "SLIDESHOW") bgMusicPlayer.play() else bgMusicPlayer.pause() }

    private fun stopAll() {
        retryJob?.cancel(); slideshowJob?.cancel(); videoPlayer.stop(); bgMusicPlayer.stop()
        binding.tvWebView.loadUrl("about:blank"); mode = "IDLE"
        binding.playerView.visibility = View.GONE; binding.ivSlideshow.visibility = View.GONE
        binding.tvWebView.visibility = View.GONE; binding.tvControlOverlay.visibility = View.GONE
        binding.idleOverlay.visibility = View.VISIBLE
    }

    private fun refreshTrackLists(tracks: Tracks) {
        audioTrackOptions.clear(); subtitleTrackOptions.clear()
        var aCnt = 1; var sCnt = 1
        tracks.groups.forEachIndexed { gIdx, group ->
            for (i in 0 until group.length) {
                val f = group.getTrackFormat(i)
                val lang = if (!f.language.isNullOrBlank() && f.language != "und") Locale(f.language!!).getDisplayLanguage(Locale.ENGLISH).replaceFirstChar { it.uppercase() } else null
                val base = f.label?.takeIf { it.isNotBlank() } ?: lang
                val sel = group.isTrackSelected(i); val sup = group.isTrackSupported(i)
                when (group.type) {
                    C.TRACK_TYPE_AUDIO -> {
                        val ch = if (f.channelCount > 0) "${f.channelCount}ch" else ""
                        val codec = f.sampleMimeType?.substringAfterLast('/')?.uppercase() ?: ""
                        val detail = listOf(ch, codec).filter { it.isNotEmpty() }.joinToString(" ")
                        val warn = if (!sup) " [TV Codec Unsupported]" else ""
                        audioTrackOptions.add(TrackOption(gIdx, i, (base ?: "Track $aCnt") + (if (detail.isNotEmpty()) " ($detail)" else "") + warn, sel, sup))
                        aCnt++
                    }
                    C.TRACK_TYPE_TEXT -> { subtitleTrackOptions.add(TrackOption(gIdx, i, base ?: "Subtitle $sCnt", sel, sup)); sCnt++ }
                }
            }
        }
    }

    private fun selectAudioTrack(optionIndex: Int) {
        val opt = audioTrackOptions.getOrNull(optionIndex) ?: return
        val grp = videoPlayer.currentTracks.groups.getOrNull(opt.groupIdx) ?: return
        videoPlayer.trackSelectionParameters = videoPlayer.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .setOverrideForType(TrackSelectionOverride(grp.mediaTrackGroup, opt.trackIdx)).build()
        refreshTrackLists(videoPlayer.currentTracks)
    }

    private fun selectSubtitleTrack(optionIndex: Int) {
        val b = videoPlayer.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
        if (optionIndex < 0) b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        else {
            val opt = subtitleTrackOptions.getOrNull(optionIndex) ?: return
            val grp = videoPlayer.currentTracks.groups.getOrNull(opt.groupIdx) ?: return
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setOverrideForType(TrackSelectionOverride(grp.mediaTrackGroup, opt.trackIdx))
        }
        videoPlayer.trackSelectionParameters = b.build()
        refreshTrackLists(videoPlayer.currentTracks)
    }

    private fun applyAspectRatio(modeStr: String) {
        binding.playerView.resizeMode = when (modeStr) {
            "FILL" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            "ZOOM" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            "FIXED_WIDTH" -> AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH
            "FIXED_HEIGHT" -> AspectRatioFrameLayout.RESIZE_MODE_FIXED_HEIGHT
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        binding.btnTvRatio.text = modeStr.replace("_", " ")
    }

    private fun cycleSpeed() {
        val speeds = listOf(0.5f, 1.0f, 1.25f, 1.5f, 2.0f)
        val cur = videoPlayer.playbackParameters.speed
        val next = speeds[(speeds.indexOfFirst { it >= cur }.takeIf { it >= 0 }?.plus(1) ?: 1) % speeds.size]
        videoPlayer.playbackParameters = PlaybackParameters(next); binding.btnTvSpeed.text = "${next}x"
    }

    private fun cycleAspectRatio() {
        val modes = listOf("FIT", "FILL", "ZOOM", "FIXED_WIDTH")
        val next = when (binding.playerView.resizeMode) {
            AspectRatioFrameLayout.RESIZE_MODE_FIT -> 1; AspectRatioFrameLayout.RESIZE_MODE_FILL -> 2
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> 3; else -> 0
        }
        applyAspectRatio(modes[next])
    }

    private fun showAudioTrackDialogOnTv() {
        if (audioTrackOptions.isEmpty()) return
        AlertDialog.Builder(this).setTitle("Audio Language")
            .setItems(audioTrackOptions.map { (if (it.selected) "✓ " else "   ") + it.label }.toTypedArray()) { _, idx -> selectAudioTrack(idx); resetOverlayTimer() }.show()
    }

    private fun showSubtitleDialogOnTv() {
        val items = (listOf("Off") + subtitleTrackOptions.map { (if (it.selected) "✓ " else "   ") + it.label }).toTypedArray()
        AlertDialog.Builder(this).setTitle("Subtitles").setItems(items) { _, idx -> selectSubtitleTrack(if (idx == 0) -1 else idx - 1); resetOverlayTimer() }.show()
    }

    private fun buildStatusJson(): JSONObject {
        refreshTrackLists(videoPlayer.currentTracks)
        val aArr = JSONArray()
        audioTrackOptions.forEachIndexed { idx, o -> aArr.put(JSONObject().put("index", idx).put("label", o.label).put("selected", o.selected).put("supported", o.supported)) }
        val sArr = JSONArray()
        subtitleTrackOptions.forEachIndexed { idx, o -> sArr.put(JSONObject().put("index", idx).put("label", o.label).put("selected", o.selected)) }
        return JSONObject()
            .put("ok", true).put("tvName", "Android TV (${Build.MODEL})").put("mode", mode)
            .put("title", currentTitle).put("resolution", activeResLabel).put("rotation", currentRotationDeg)
            .put("positionMs", if (mode == "VIDEO") videoPlayer.currentPosition else 0L)
            .put("durationMs", if (mode == "VIDEO") videoPlayer.duration.coerceAtLeast(0L) else 0L)
            .put("isPlaying", if (mode == "VIDEO") videoPlayer.isPlaying else (slideshowJob?.isActive == true))
            .put("audioTracks", aArr).put("subtitleTracks", sArr)
    }

    private fun preferMaxTvDisplayMode(): String {
        return try {
            val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else @Suppress("DEPRECATION") windowManager.defaultDisplay
            val modes = disp?.supportedModes ?: return "Auto Max"
            val best = modes.maxWithOrNull(compareBy({ it.physicalWidth * it.physicalHeight }, { it.refreshRate })) ?: return "Auto Max"
            val params = window.attributes; params.preferredDisplayModeId = best.modeId; window.attributes = params
            val tag = when { best.physicalWidth >= 3840 -> "4K"; best.physicalWidth >= 2560 -> "2K"; best.physicalWidth >= 1920 -> "1080p"; else -> "${best.physicalHeight}p" }
            "$tag ${best.physicalWidth}×${best.physicalHeight} @ ${best.refreshRate.toInt()}Hz"
        } catch (_: Exception) { "Auto Max" }
    }

    private fun formatTime(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        val h = total / 3600; val m = (total % 3600) / 60; val s = total % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    private fun getLocalIp(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) return ip
                    }
                }
            }
            null
        } catch (_: Exception) { null }
    }
}
