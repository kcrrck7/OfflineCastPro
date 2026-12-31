package com.offlinecast.mobile

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.offlinecast.mobile.databinding.ActivityMainBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var serverService: MediaServerService? = null
    private var isBound = false

    private var remoteClient: TvRemoteClient? = null
    private var activeDlnaControlUrl: String? = null
    private var connectedTvIp = ""
    private var connectedTvPort = 8090
    private var statusJob: Job? = null
    private var missedHeartbeats = 0
    private var isTvVerifiedConnected = false

    private var lastStreamUrl: String? = null
    private var selectedBgMusicUrl: String? = null
    private var selectedBgMusicName: String? = null
    private var slideIntervalSec = 5
    private var bgMusicPlaying = true
    private var keepAwake = false
    private var currentSpeed = 1.0f
    private var currentAspect = "FIT"
    private var currentRotation = 0
    private var isUserSeeking = false
    private var tvDurationMs = 0L
    private var lastResolution = "Auto Max"

    private var audioTracks = listOf<Triple<Int, String, Boolean>>()
    private var subtitleTracks = listOf<Triple<Int, String, Boolean>>()

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            serverService = (service as MediaServerService.LocalBinder).getService()
            isBound = true
        }
        override fun onServiceDisconnected(name: ComponentName?) { isBound = false; serverService = null }
    }

    private val pickVideoLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri -> uri?.let { castVideo(it) } }
    private val pickPhotosLauncher = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris -> if (uris.isNotEmpty()) castPhotos(uris) }
    private val pickMp3Launcher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri -> uri?.let { selectBgMp3(it) } }
    private val requestImagePermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) showAlbumPickerDialog() else pickPhotosLauncher.launch("image/*")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val serviceIntent = Intent(this, MediaServerService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent) else startService(serviceIntent)
        bindService(serviceIntent, serviceConn, Context.BIND_AUTO_CREATE)

        updateBatteryButtonState()
        setupButtons()
        discoverTvs()
    }

    override fun onResume() { super.onResume(); updateBatteryButtonState() }

    override fun onDestroy() {
        super.onDestroy(); statusJob?.cancel()
        if (isBound) { unbindService(serviceConn); isBound = false }
    }

    private fun getSavedTvIp(): String? = getSharedPreferences("offlinecast_prefs", Context.MODE_PRIVATE).getString("last_tv_ip", null)
    private fun saveTvIp(ip: String) = getSharedPreferences("offlinecast_prefs", Context.MODE_PRIVATE).edit().putString("last_tv_ip", ip).apply()

    private fun updateBatteryButtonState() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoring = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) pm.isIgnoringBatteryOptimizations(packageName) else true
        binding.btnBatteryFix.text = if (ignoring) "Screen-Off ✓" else "Screen-Off Fix"
    }

    private fun requestBatteryExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply { data = Uri.parse("package:$packageName") }) }
            catch (_: Exception) { try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {} }
        }
    }

    private fun setupButtons() {
        binding.btnBatteryFix.setOnClickListener { requestBatteryExemption() }
        binding.btnWebReceiverQr.setOnClickListener { showUniversalConnectionGuideDialog() }
        binding.btnCopyStreamUrl.setOnClickListener {
            val ip = NetworkUtils.getLocalIpAddress()
            val urlToCopy = lastStreamUrl ?: (if (ip != null) "http://$ip:8088/tv" else null)
            if (urlToCopy == null) {
                Toast.makeText(this, "Connect to Wi-Fi or turn on Hotspot first", Toast.LENGTH_SHORT).show()
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("OfflineCast URL", urlToCopy))
                Toast.makeText(this, "Copied: $urlToCopy", Toast.LENGTH_LONG).show()
            }
        }

        binding.btnKeepAwake.setOnClickListener {
            keepAwake = !keepAwake
            if (keepAwake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            binding.btnKeepAwake.text = if (keepAwake) "Keep On: ON" else "Keep On: OFF"
        }

        binding.btnDiscoverTv.setOnClickListener { discoverTvs() }
        binding.btnConnectIp.setOnClickListener {
            val ip = binding.etTvIp.text.toString().trim()
            if (ip.isNotEmpty()) connectToOfflineCastTv(ip, 8090, "Android TV ($ip)", "Auto Max")
        }

        binding.btnPickVideo.setOnClickListener { pickVideoLauncher.launch("video/*") }
        binding.btnPickPhotos.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Cast Photos to TV")
                .setItems(arrayOf("Select Photo Album / Folder (1-Tap)", "Pick Individual Photos")) { _, idx ->
                    if (idx == 0) openAlbumPicker() else pickPhotosLauncher.launch("image/*")
                }.show()
        }
        binding.btnPickMp3.setOnClickListener { pickMp3Launcher.launch("audio/*") }
        binding.btnOpenWebCast.setOnClickListener {
            startActivity(Intent(this, WebCastActivity::class.java).apply {
                putExtra("tv_ip", connectedTvIp); putExtra("tv_port", connectedTvPort)
            })
        }

        binding.btnRotateTv.setOnClickListener {
            currentRotation = (currentRotation + 90) % 360
            binding.btnRotateTv.text = "Rotate: $currentRotation°"
            serverService?.mediaServer?.updateWebReceiverState { it.put("rotation", currentRotation) }
            sendCmd("SET_ROTATION", JSONObject().put("degrees", currentRotation))
        }

        binding.btnPlayPause.setOnClickListener {
            serverService?.mediaServer?.updateWebReceiverState { it.put("playing", !it.optBoolean("playing", true)) }
            activeDlnaControlUrl?.let { dlnaUrl -> lifecycleScope.launch { DlnaCaster.pause(dlnaUrl) } }
            sendCmd("TOGGLE_PLAY_PAUSE")
        }
        binding.btnPrev.setOnClickListener { sendCmd("PREV") }
        binding.btnNext.setOnClickListener { sendCmd("NEXT") }
        binding.btnRewind.setOnClickListener { sendCmd("SEEK_RELATIVE", JSONObject().put("deltaMs", -10000L)) }
        binding.btnForward.setOnClickListener { sendCmd("SEEK_RELATIVE", JSONObject().put("deltaMs", 10000L)) }
        binding.btnStop.setOnClickListener {
            serverService?.mediaServer?.updateWebReceiverState { it.put("mode", "IDLE").put("playing", false) }
            activeDlnaControlUrl?.let { dlnaUrl -> lifecycleScope.launch { DlnaCaster.stop(dlnaUrl) } }
            sendCmd("STOP")
        }
        binding.btnAudioTrack.setOnClickListener { showAudioTrackDialog() }
        binding.btnSubtitles.setOnClickListener { showSubtitleDialog() }

        binding.btnSpeed.setOnClickListener {
            val speeds = arrayOf("0.5x", "0.75x", "1.0x", "1.25x", "1.5x", "2.0x")
            val vals = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
            AlertDialog.Builder(this).setTitle("Playback Speed").setItems(speeds) { _, idx ->
                currentSpeed = vals[idx]
                binding.btnSpeed.text = "Speed: ${speeds[idx]}"
                serverService?.mediaServer?.updateWebReceiverState { it.put("speed", currentSpeed.toDouble()) }
                sendCmd("SET_SPEED", JSONObject().put("speed", currentSpeed.toDouble()))
            }.show()
        }

        binding.btnAspect.setOnClickListener {
            val labels = arrayOf("Fit", "Fill", "Zoom", "Fixed Width", "Fixed Height")
            val modes = arrayOf("FIT", "FILL", "ZOOM", "FIXED_WIDTH", "FIXED_HEIGHT")
            AlertDialog.Builder(this).setTitle("Aspect Ratio").setItems(labels) { _, idx ->
                currentAspect = modes[idx]
                binding.btnAspect.text = "Ratio: ${labels[idx]}"
                serverService?.mediaServer?.updateWebReceiverState { it.put("aspectRatio", currentAspect) }
                sendCmd("SET_ASPECT_RATIO", JSONObject().put("mode", currentAspect))
            }.show()
        }

        binding.btnSlideInterval.setOnClickListener {
            val labels = arrayOf("3 sec", "5 sec", "8 sec", "10 sec", "15 sec")
            val secs = intArrayOf(3, 5, 8, 10, 15)
            AlertDialog.Builder(this).setTitle("Slideshow Interval").setItems(labels) { _, idx ->
                slideIntervalSec = secs[idx]
                binding.btnSlideInterval.text = "Slide: ${slideIntervalSec}s"
                serverService?.mediaServer?.updateWebReceiverState { it.put("slideIntervalMs", slideIntervalSec * 1000L) }
                sendCmd("SET_SLIDE_INTERVAL", JSONObject().put("intervalMs", slideIntervalSec * 1000L))
            }.show()
        }

        binding.btnToggleBgMusic.setOnClickListener {
            bgMusicPlaying = !bgMusicPlaying
            binding.btnToggleBgMusic.text = if (bgMusicPlaying) "BG Music: ON" else "BG Music: OFF"
            serverService?.mediaServer?.updateWebReceiverState { it.put("bgMusicEnabled", bgMusicPlaying) }
            sendCmd("TOGGLE_BG_MUSIC", JSONObject().put("enabled", bgMusicPlaying))
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && tvDurationMs > 0) binding.tvPosition.text = formatTime((tvDurationMs * progress) / 1000L)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) { isUserSeeking = true }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = false
                if (tvDurationMs > 0 && seekBar != null) {
                    val target = (tvDurationMs * seekBar.progress) / 1000L
                    binding.tvPosition.text = formatTime(target)
                    serverService?.mediaServer?.updateWebReceiverState { it.put("seekToSec", target / 1000.0) }
                    activeDlnaControlUrl?.let { dlnaUrl -> lifecycleScope.launch { DlnaCaster.seekTo(dlnaUrl, target) } }
                    sendCmd("SEEK_TO", JSONObject().put("positionMs", target))
                }
            }
        })

        binding.seekVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    serverService?.mediaServer?.updateWebReceiverState { it.put("volume", progress / 100.0) }
                    sendCmd("SET_VOLUME", JSONObject().put("volume", progress / 100.0))
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun showUniversalConnectionGuideDialog() {
        val ip = NetworkUtils.getLocalIpAddress()
        val tvUrl = if (ip != null) "http://$ip:8088/tv" else "Connect Wi-Fi or turn on Hotspot"
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(40, 30, 40, 20)
        }
        val guideText = TextView(this).apply {
            text = "2 Easy Ways to Connect ANY Smart TV:\n\n" +
                "(A) Android TV / Fire TV / DLNA TV (Samsung, LG, Sony):\n" +
                "Tap 'Find TVs' for 1-tap automatic casting.\n\n" +
                "(B) ANY Smart TV Browser (No App Needed):\n" +
                "Open your TV's web browser & type:\n$tvUrl"
            textSize = 14f
        }
        container.addView(guideText)

        if (ip != null) {
            generateQrBitmap(tvUrl, 480)?.let { bmp ->
                val iv = ImageView(this).apply {
                    setImageBitmap(bmp)
                    setPadding(0, 24, 0, 12)
                }
                container.addView(iv)
            }
        }

        AlertDialog.Builder(this)
            .setTitle("Universal Smart TV Connection")
            .setView(container)
            .setPositiveButton("Copy TV Browser URL") { _, _ ->
                if (ip != null) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("TV Receiver URL", tvUrl))
                    Toast.makeText(this, "Copied: $tvUrl", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun generateQrBitmap(content: String, size: Int): Bitmap? {
        return try {
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
            for (x in 0 until size) {
                for (y in 0 until size) {
                    bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
                }
            }
            bmp
        } catch (_: Exception) { null }
    }

    private fun discoverTvs() {
        binding.tvConnectionStatus.text = "Scanning Android TV, Fire TV & DLNA Smart TVs..."
        binding.tvBadgeMode.text = "SCANNING..."
        lifecycleScope.launch {
            val tvs = TvDiscoveryClient.discoverTvs(getSavedTvIp())
            val ip = NetworkUtils.getLocalIpAddress()
            val webOption = if (ip != null) "Any Smart TV Browser (http://$ip:8088/tv)" else null
            if (tvs.isEmpty()) {
                isTvVerifiedConnected = false
                binding.tvConnectionStatus.text = if (ip != null)
                    "No TV app found. Open http://$ip:8088/tv on any Smart TV browser or enter TV IP."
                else "Connect Wi-Fi or turn on Hotspot, then tap Find TVs."
                binding.tvBadgeMode.text = "WEB RECEIVER"
            } else if (tvs.size == 1 && tvs.first().protocol == TvProtocol.OFFLINECAST_TV) {
                val tv = tvs.first()
                connectToOfflineCastTv(tv.ip, tv.port, tv.name, tv.resolution)
            } else {
                val labels = tvs.map { "${it.name} (${it.ip}) • ${it.resolution}" } + listOfNotNull(webOption)
                AlertDialog.Builder(this@MainActivity).setTitle("Available TVs").setItems(labels.toTypedArray()) { _, idx ->
                    if (idx < tvs.size) {
                        val tv = tvs[idx]
                        if (tv.protocol == TvProtocol.DLNA_UPNP && tv.dlnaControlUrl != null) {
                            connectToDlnaTv(tv)
                        } else {
                            connectToOfflineCastTv(tv.ip, tv.port, tv.name, tv.resolution)
                        }
                    } else {
                        showUniversalConnectionGuideDialog()
                    }
                }.show()
            }
        }
    }

    private fun connectToDlnaTv(tv: DiscoveredTv) {
        statusJob?.cancel()
        remoteClient = null
        activeDlnaControlUrl = tv.dlnaControlUrl
        connectedTvIp = tv.ip
        isTvVerifiedConnected = true
        binding.etTvIp.setText(tv.ip)
        binding.tvConnectionStatus.text = "✓ DLNA Connected: ${tv.name} (${tv.ip})"
        binding.tvBadgeMode.text = "DLNA READY"
    }

    private fun connectToOfflineCastTv(ip: String, port: Int, name: String, res: String) {
        activeDlnaControlUrl = null
        binding.etTvIp.setText(ip)
        binding.tvConnectionStatus.text = "Connecting to $ip..."
        binding.tvBadgeMode.text = "CONNECTING..."
        val candidateClient = TvRemoteClient(ip, port)
        lifecycleScope.launch {
            val reply = candidateClient.sendCommand(JSONObject().put("action", "CONNECT_PHONE").put("phoneName", Build.MODEL ?: "Mobile Remote"))
            if (reply != null && reply.optBoolean("ok", false)) {
                connectedTvIp = ip; connectedTvPort = port; remoteClient = candidateClient
                missedHeartbeats = 0; isTvVerifiedConnected = true; saveTvIp(ip)
                val tvName = reply.optString("tvName", name)
                lastResolution = reply.optString("resolution", res)
                binding.tvConnectionStatus.text = "✓ Connected: $tvName ($ip)"
                binding.tvBadgeMode.text = "CONNECTED • $lastResolution"
                updateUiFromTvStatus(reply); startStatusPolling()
            } else {
                isTvVerifiedConnected = false; remoteClient = null
                binding.tvConnectionStatus.text = "✕ TV not reachable at $ip. Use 'Any TV Browser / QR' for non-Android TVs."
                binding.tvBadgeMode.text = "NOT CONNECTED"
            }
        }
    }

    private fun castVideo(uri: Uri) {
        val server = serverService?.mediaServer
        val localIp = NetworkUtils.getLocalIpAddress()
        if (server == null || localIp == null) {
            Toast.makeText(this, "Turn on Wi-Fi or Hotspot first", Toast.LENGTH_SHORT).show(); return
        }
        val served = server.registerMedia(uri, "video/mp4")
        val url = server.buildUrl(localIp, served)
        lastStreamUrl = url
        binding.tvNowPlaying.text = served.fileName

        // Always update Universal Web Receiver (/tv) too so browser-based Smart TVs play immediately
        server.updateWebReceiverState {
            it.put("mode", "VIDEO").put("url", url).put("title", served.fileName)
                .put("playing", true).put("rotation", currentRotation).put("speed", currentSpeed.toDouble())
                .put("aspectRatio", currentAspect).put("seekToSec", -1.0)
        }

        activeDlnaControlUrl?.let { dlnaUrl ->
            lifecycleScope.launch {
                val ok = DlnaCaster.playMedia(dlnaUrl, url, served.fileName, served.mimeType)
                Toast.makeText(this@MainActivity, if (ok) "Casting to DLNA Smart TV!" else "DLNA TV busy — try TV Browser URL", Toast.LENGTH_SHORT).show()
            }
            return
        }

        sendCmd("PLAY_VIDEO", JSONObject()
            .put("url", url).put("title", served.fileName)
            .put("speed", currentSpeed.toDouble()).put("aspectRatio", currentAspect)
            .put("rotation", currentRotation))
    }

    private fun selectBgMp3(uri: Uri) {
        val server = serverService?.mediaServer ?: return
        val localIp = NetworkUtils.getLocalIpAddress() ?: return
        val served = server.registerMedia(uri, "audio/mpeg")
        selectedBgMusicUrl = server.buildUrl(localIp, served)
        selectedBgMusicName = served.fileName
        server.updateWebReceiverState { it.put("bgMusicUrl", selectedBgMusicUrl).put("bgMusicEnabled", bgMusicPlaying) }
        Toast.makeText(this, "BG MP3 ready: ${served.fileName}", Toast.LENGTH_SHORT).show()
        sendCmd("SET_BG_MUSIC", JSONObject().put("url", selectedBgMusicUrl).put("title", selectedBgMusicName).put("enabled", bgMusicPlaying))
    }

    private fun openAlbumPicker() {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) android.Manifest.permission.READ_MEDIA_IMAGES else android.Manifest.permission.READ_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) showAlbumPickerDialog()
        else requestImagePermLauncher.launch(perm)
    }

    private fun showAlbumPickerDialog() {
        val albums = LinkedHashMap<String, MutableList<Uri>>()
        val proj = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
        contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, proj, null, null, "${MediaStore.Images.Media.DATE_MODIFIED} DESC")?.use { c ->
            val idIdx = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val bIdx = c.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
            while (c.moveToNext()) {
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(idIdx))
                albums.getOrPut(c.getString(bIdx)?.takeIf { it.isNotBlank() } ?: "Photos") { mutableListOf() }.add(uri)
            }
        }
        if (albums.isEmpty()) { Toast.makeText(this, "No photo albums found", Toast.LENGTH_SHORT).show(); return }
        val names = albums.keys.toList()
        AlertDialog.Builder(this).setTitle("Select Album to Play on TV")
            .setItems(names.map { "$it  (${albums[it]?.size ?: 0} photos)" }.toTypedArray()) { _, idx ->
                albums[names[idx]]?.let { castPhotos(it) }
            }.show()
    }

    private fun castPhotos(uris: List<Uri>) {
        val server = serverService?.mediaServer
        val localIp = NetworkUtils.getLocalIpAddress()
        if (server == null || localIp == null) { Toast.makeText(this, "Turn on Wi-Fi or Hotspot first", Toast.LENGTH_SHORT).show(); return }
        val urls = JSONArray()
        uris.forEach { urls.put(server.buildUrl(localIp, server.registerMedia(it, "image/jpeg"))) }
        server.updateWebReceiverState {
            it.put("mode", "SLIDESHOW").put("slideUrls", urls).put("slideIntervalMs", slideIntervalSec * 1000L)
                .put("rotation", currentRotation).put("title", "Photo Slideshow (${uris.size})")
                .put("bgMusicUrl", selectedBgMusicUrl ?: "").put("bgMusicEnabled", bgMusicPlaying)
        }
        val payload = JSONObject().put("urls", urls).put("intervalMs", slideIntervalSec * 1000L).put("rotation", currentRotation)
        if (selectedBgMusicUrl != null) payload.put("bgMusicUrl", selectedBgMusicUrl).put("bgMusicTitle", selectedBgMusicName ?: "Background Song")
        binding.tvNowPlaying.text = "Slideshow (${uris.size} photos)" + (if (selectedBgMusicName != null) " • ♪ $selectedBgMusicName" else "")
        sendCmd("PLAY_SLIDESHOW", payload)
    }

    private fun sendCmd(action: String, extras: JSONObject? = null) {
        val client = remoteClient ?: return
        val payload = (extras ?: JSONObject()).put("action", action)
        lifecycleScope.launch { client.sendCommand(payload)?.let { updateUiFromTvStatus(it) } }
    }

    private fun startStatusPolling() {
        statusJob?.cancel()
        statusJob = lifecycleScope.launch {
            while (isActive) {
                val res = remoteClient?.sendCommand(JSONObject().put("action", "GET_STATUS"))
                if (res != null) {
                    missedHeartbeats = 0
                    if (!isTvVerifiedConnected) {
                        isTvVerifiedConnected = true
                        binding.tvConnectionStatus.text = "✓ Reconnected: ${res.optString("tvName", "Android TV")} ($connectedTvIp)"
                    }
                    updateUiFromTvStatus(res)
                } else {
                    missedHeartbeats++
                    if (missedHeartbeats >= 3) {
                        isTvVerifiedConnected = false
                        binding.tvConnectionStatus.text = "⚠ TV Disconnected ($connectedTvIp) — Reconnecting..."
                        binding.tvBadgeMode.text = "DISCONNECTED"
                    }
                }
                delay(1200)
            }
        }
    }

    private fun updateUiFromTvStatus(status: JSONObject) {
        lastResolution = status.optString("resolution", lastResolution)
        status.optString("title", "").takeIf { it.isNotEmpty() }?.let { binding.tvNowPlaying.text = it }
        binding.btnPlayPause.text = if (status.optBoolean("isPlaying", false)) "Pause" else "Play"
        val rot = status.optInt("rotation", currentRotation)
        currentRotation = rot
        binding.btnRotateTv.text = "Rotate: $rot°"
        tvDurationMs = status.optLong("durationMs", 0L)
        val posMs = status.optLong("positionMs", 0L)
        if (!isUserSeeking && tvDurationMs > 0) {
            binding.seekBar.progress = ((posMs * 1000L) / tvDurationMs).toInt().coerceIn(0, 1000)
            binding.tvPosition.text = formatTime(posMs)
            binding.tvDuration.text = formatTime(tvDurationMs)
        }
        status.optJSONArray("audioTracks")?.let { arr ->
            audioTracks = (0 until arr.length()).map { i -> val o = arr.getJSONObject(i); Triple(o.optInt("index"), o.optString("label"), o.optBoolean("selected", false)) }
        }
        status.optJSONArray("subtitleTracks")?.let { arr ->
            subtitleTracks = (0 until arr.length()).map { i -> val o = arr.getJSONObject(i); Triple(o.optInt("index"), o.optString("label"), o.optBoolean("selected", false)) }
        }
        binding.tvStreamMeta.text = "TV Output: $lastResolution • Audio: ${audioTracks.size} • Subs: ${subtitleTracks.size}"
        binding.tvBadgeMode.text = "CONNECTED • $lastResolution"
    }

    private fun showAudioTrackDialog() {
        lifecycleScope.launch {
            remoteClient?.sendCommand(JSONObject().put("action", "GET_STATUS"))?.let { updateUiFromTvStatus(it) }
            if (audioTracks.isEmpty()) { Toast.makeText(this@MainActivity, "Wait a moment for video to load audio tracks", Toast.LENGTH_SHORT).show(); return@launch }
            AlertDialog.Builder(this@MainActivity).setTitle("Select Audio Language")
                .setItems(audioTracks.map { (if (it.third) "✓ " else "   ") + it.second }.toTypedArray()) { _, idx ->
                    sendCmd("SET_AUDIO_TRACK", JSONObject().put("index", audioTracks[idx].first))
                }.show()
        }
    }

    private fun showSubtitleDialog() {
        val labels = (listOf("Off") + subtitleTracks.map { (if (it.third) "✓ " else "   ") + it.second }).toTypedArray()
        AlertDialog.Builder(this).setTitle("Select Subtitles").setItems(labels) { _, idx ->
            sendCmd("SET_SUBTITLE_TRACK", JSONObject().put("index", if (idx == 0) -1 else subtitleTracks[idx - 1].first))
        }.show()
    }

    private fun formatTime(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        val h = total / 3600; val m = (total % 3600) / 60; val s = total % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }
}
