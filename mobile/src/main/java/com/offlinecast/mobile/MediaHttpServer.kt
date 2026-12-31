package com.offlinecast.mobile

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.FilterInputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Multi-threaded Offline HTTP Range Server + Universal Smart TV Web Receiver (/tv).
 * Works on Samsung Tizen, LG WebOS, Roku, Fire TV, Android TV browsers, and any Smart TV without installing an app.
 */
class MediaHttpServer(
    private val contentResolver: ContentResolver,
    port: Int = 8088
) : NanoHTTPD(port) {

    init {
        val pool = Executors.newCachedThreadPool()
        setAsyncRunner(object : AsyncRunner {
            private val running = ConcurrentHashMap.newKeySet<ClientHandler>()
            override fun closeAll() { running.toList().forEach { it.close() }; running.clear() }
            override fun closed(clientHandler: ClientHandler) { running.remove(clientHandler) }
            override fun exec(code: ClientHandler) { running.add(code); pool.execute(code) }
        })
    }

    data class ServedMedia(val id: String, val uri: Uri, val mimeType: String, val fileName: String, val size: Long)
    private val mediaMap = ConcurrentHashMap<String, ServedMedia>()

    // Live Universal Web Receiver State (polled by any Smart TV browser at http://<phone-ip>:8088/tv)
    private val seq = AtomicLong(1)
    @Volatile private var webState = JSONObject()
        .put("seq", 1)
        .put("mode", "IDLE")
        .put("title", "Ready")
        .put("url", "")
        .put("playing", false)
        .put("rotation", 0)
        .put("speed", 1.0)
        .put("volume", 1.0)
        .put("aspectRatio", "FIT")
        .put("slideIntervalMs", 5000L)
        .put("bgMusicUrl", "")
        .put("bgMusicEnabled", true)
        .put("seekToSec", -1.0)
        .put("slideUrls", JSONArray())

    fun updateWebReceiverState(modifier: (JSONObject) -> Unit) {
        synchronized(this) {
            val copy = JSONObject(webState.toString())
            modifier(copy)
            copy.put("seq", seq.incrementAndGet())
            webState = copy
        }
    }

    fun registerMedia(uri: Uri, fallbackMime: String): ServedMedia {
        var name = "media"
        var size = -1L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (nIdx >= 0) name = c.getString(nIdx) ?: name
                if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
            }
        }
        if (size <= 0L) {
            try { contentResolver.openFileDescriptor(uri, "r")?.use { if (it.statSize > 0L) size = it.statSize } } catch (_: Exception) {}
        }
        val detectedMime = guessMimeType(name, contentResolver.getType(uri) ?: fallbackMime)
        val served = ServedMedia(UUID.randomUUID().toString(), uri, detectedMime, name, size)
        mediaMap[served.id] = served
        return served
    }

    private fun guessMimeType(fileName: String, current: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "mkv" -> "video/x-matroska"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "ts", "m2ts" -> "video/mp2t"
        "m3u8" -> "application/vnd.apple.mpegurl"
        "mp3" -> "audio/mpeg"
        "m4a", "aac" -> "audio/mp4"
        "wav" -> "audio/wav"
        "flac" -> "audio/flac"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> current
    }

    fun buildUrl(hostIp: String, media: ServedMedia): String = "http://$hostIp:$listeningPort/media/${media.id}"
    fun buildTvReceiverUrl(hostIp: String): String = "http://$hostIp:$listeningPort/tv"

    override fun serve(session: IHTTPSession): Response {
        val path = session.uri
        if (path == "/" || path == "/tv") {
            val res = newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", UNIVERSAL_TV_HTML)
            res.addHeader("Cache-Control", "no-store")
            return res
        }
        if (path == "/api/tv-state") {
            val res = newFixedLengthResponse(Response.Status.OK, "application/json", webState.toString())
            res.addHeader("Access-Control-Allow-Origin", "*")
            res.addHeader("Cache-Control", "no-store")
            return res
        }
        if (!path.startsWith("/media/")) return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not Found")
        val media = mediaMap[path.removePrefix("/media/").trim()]
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Media not found")
        val totalLength = media.size
        if (session.method == Method.HEAD) {
            val res = newFixedLengthResponse(Response.Status.OK, media.mimeType, "")
            res.addHeader("Accept-Ranges", "bytes")
            res.addHeader("Access-Control-Allow-Origin", "*")
            if (totalLength > 0) res.addHeader("Content-Length", totalLength.toString())
            res.addHeader("Connection", "keep-alive")
            return res
        }
        return try {
            val rangeHeader = session.headers["range"]
            if (rangeHeader != null && rangeHeader.startsWith("bytes=") && totalLength > 0) {
                val spec = rangeHeader.removePrefix("bytes=").trim()
                val dashIdx = spec.indexOf('-')
                val startStr = if (dashIdx >= 0) spec.substring(0, dashIdx).trim() else spec
                val endStr = if (dashIdx >= 0) spec.substring(dashIdx + 1).trim() else ""
                val start: Long
                val end: Long
                if (startStr.isEmpty() && endStr.isNotEmpty()) {
                    start = (totalLength - (endStr.toLongOrNull() ?: 0L)).coerceAtLeast(0L)
                    end = totalLength - 1
                } else {
                    start = (startStr.toLongOrNull() ?: 0L).coerceIn(0L, totalLength - 1)
                    end = (if (endStr.isNotEmpty()) endStr.toLongOrNull() ?: (totalLength - 1) else (totalLength - 1)).coerceIn(start, totalLength - 1)
                }
                val contentLength = (end - start) + 1
                val stream = openSeekableStream(media.uri, start)
                    ?: return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Cannot open stream")
                val res = newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, media.mimeType, BoundedInputStream(stream, contentLength), contentLength)
                res.addHeader("Accept-Ranges", "bytes")
                res.addHeader("Access-Control-Allow-Origin", "*")
                res.addHeader("Connection", "keep-alive")
                res.addHeader("Cache-Control", "no-store")
                res.addHeader("Content-Length", contentLength.toString())
                res.addHeader("Content-Range", "bytes $start-$end/$totalLength")
                res
            } else {
                val inputStream = openSeekableStream(media.uri, 0L)
                    ?: return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Cannot open stream")
                val res = if (totalLength > 0) newFixedLengthResponse(Response.Status.OK, media.mimeType, inputStream, totalLength)
                else newChunkedResponse(Response.Status.OK, media.mimeType, inputStream)
                res.addHeader("Accept-Ranges", "bytes")
                res.addHeader("Access-Control-Allow-Origin", "*")
                res.addHeader("Connection", "keep-alive")
                res
            }
        } catch (e: Exception) {
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Stream error: ${e.message}")
        }
    }

    private fun openSeekableStream(uri: Uri, startOffset: Long): InputStream? {
        try {
            val pfd = contentResolver.openFileDescriptor(uri, "r")
            if (pfd != null) {
                val fis = ParcelFileDescriptor.AutoCloseInputStream(pfd)
                if (startOffset > 0L) {
                    try { fis.channel.position(startOffset) } catch (_: Exception) { skipFully(fis, startOffset) }
                }
                return fis
            }
        } catch (_: Exception) {}
        val fallback = contentResolver.openInputStream(uri) ?: return null
        if (startOffset > 0L) skipFully(fallback, startOffset)
        return fallback
    }

    private fun skipFully(stream: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val buf = ByteArray(256 * 1024)
        while (remaining > 0) {
            val s = stream.skip(remaining)
            if (s > 0) remaining -= s
            else {
                val r = stream.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (r == -1) break
                remaining -= r
            }
        }
    }

    private class BoundedInputStream(source: InputStream, private var remaining: Long) : FilterInputStream(source) {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = super.read()
            if (b >= 0) remaining--
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val n = super.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }
    }

    companion object {
        private val UNIVERSAL_TV_HTML = """<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>OfflineCast Pro • Universal TV Receiver</title>
<style>
  html,body{margin:0;padding:0;width:100%;height:100%;background:#000;color:#fff;font-family:sans-serif;overflow:hidden}
  #stage{position:fixed;inset:0;display:flex;align-items:center;justify-content:center;background:#000}
  #vid,#img{max-width:100%;max-height:100%;transition:transform .25s ease;display:none}
  #idle{text-align:center;padding:30px}
  .badge{display:inline-block;background:#064E3B;color:#6EE7B7;padding:8px 18px;border-radius:999px;font-weight:bold;margin-top:12px}
  #bar{position:fixed;left:0;right:0;bottom:0;background:rgba(9,13,22,.88);padding:14px 20px;display:flex;gap:10px;align-items:center;opacity:0;transition:opacity .25s}
  #bar.show{opacity:1}
  button{background:#1E293B;color:#fff;border:2px solid #334155;border-radius:8px;padding:8px 14px;font-size:15px;cursor:pointer}
  button:focus,button:hover{background:#0284C7;border-color:#7DD3FC;outline:none}
  #title{flex:1;font-weight:bold;font-size:16px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
</style>
</head>
<body>
<div id="stage">
  <div id="idle">
    <h1 style="font-size:38px;margin:0">OfflineCast Pro</h1>
    <div class="badge">● Display Connected (Universal TV Web Receiver)</div>
    <p style="color:#94A3B8;margin-top:14px">Cast any Video, Photo Slideshow + BG MP3, or Web Stream from your phone.</p>
  </div>
  <video id="vid" playsinline controls></video>
  <img id="img" alt="Slideshow"/>
  <audio id="bgm" loop></audio>
</div>
<div id="bar">
  <div id="title">Ready</div>
  <button onclick="togglePlay()">Play/Pause</button>
  <button onclick="seekBy(-10)">-10s</button>
  <button onclick="seekBy(10)">+10s</button>
  <button onclick="rotateLocal()">Rotate</button>
  <button onclick="goFs()">Fullscreen</button>
</div>
<script>
var lastSeq=0,curUrl='',curRot=0,slides=[],sIdx=0,sTimer=null,barTimer=null;
var vid=document.getElementById('vid'),img=document.getElementById('img'),bgm=document.getElementById('bgm'),idle=document.getElementById('idle'),bar=document.getElementById('bar'),ttl=document.getElementById('title');
function showBar(){bar.classList.add('show');clearTimeout(barTimer);barTimer=setTimeout(function(){bar.classList.remove('show');},5000);}
function applyTransform(el,deg,ratio){
  var scale=(deg%180!==0)?' scale(0.72)':'';
  el.style.transform='rotate('+deg+'deg)'+scale;
  el.style.objectFit=(ratio==='FILL')?'fill':(ratio==='ZOOM'?'cover':'contain');
}
function rotateLocal(){curRot=(curRot+90)%360;applyTransform(vid,curRot,'FIT');applyTransform(img,curRot,'FIT');showBar();}
function togglePlay(){if(vid.style.display==='block'){if(vid.paused)vid.play();else vid.pause();}showBar();}
function seekBy(s){if(vid.style.display==='block'){vid.currentTime=Math.max(0,vid.currentTime+s);}showBar();}
function goFs(){var d=document.documentElement;if(d.requestFullscreen)d.requestFullscreen();showBar();}
document.addEventListener('keydown',function(e){showBar();if(e.key==='ArrowLeft')seekBy(-10);if(e.key==='ArrowRight')seekBy(10);if(e.key==='Enter'||e.key===' ')togglePlay();});
document.addEventListener('mousemove',showBar);
function startSlides(urls,ms){
  clearInterval(sTimer);slides=urls||[];sIdx=0;
  if(!slides.length)return;
  img.src=slides[0];
  sTimer=setInterval(function(){sIdx=(sIdx+1)%slides.length;img.src=slides[sIdx];},Math.max(2000,ms||5000));
}
async function poll(){
  try{
    var r=await fetch('/api/tv-state',{cache:'no-store'});
    var st=await r.json();
    if(st.seq!==lastSeq){
      lastSeq=st.seq;ttl.textContent=st.title||'OfflineCast Pro';
      curRot=st.rotation||0;
      if(st.mode==='VIDEO'){
        clearInterval(sTimer);bgm.pause();idle.style.display='none';img.style.display='none';vid.style.display='block';
        if(st.url&&st.url!==curUrl){curUrl=st.url;vid.src=st.url;vid.play().catch(function(){});}
        vid.playbackRate=st.speed||1;vid.volume=st.volume!=null?st.volume:1;
        applyTransform(vid,curRot,st.aspectRatio||'FIT');
        if(st.seekToSec>=0){vid.currentTime=st.seekToSec;}
        if(st.playing&&vid.paused)vid.play().catch(function(){});
        if(!st.playing&&!vid.paused)vid.pause();
      }else if(st.mode==='SLIDESHOW'){
        vid.pause();idle.style.display='none';vid.style.display='none';img.style.display='block';
        applyTransform(img,curRot,'FIT');
        if(JSON.stringify(st.slideUrls)!==JSON.stringify(slides))startSlides(st.slideUrls,st.slideIntervalMs);
        if(st.bgMusicUrl&&bgm.src!==st.bgMusicUrl){bgm.src=st.bgMusicUrl;}
        if(st.bgMusicEnabled&&st.bgMusicUrl)bgm.play().catch(function(){});else bgm.pause();
      }else if(st.mode==='IDLE'){
        clearInterval(sTimer);vid.pause();bgm.pause();curUrl='';
        vid.style.display='none';img.style.display='none';idle.style.display='block';
      }
      showBar();
    }
  }catch(e){}
  setTimeout(poll,800);
}
poll();
</script>
</body>
</html>"""
    }
}
