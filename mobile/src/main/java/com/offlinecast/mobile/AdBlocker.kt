package com.offlinecast.mobile

import android.net.Uri

object AdBlocker {
    private val blockedHosts = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adservice.google.com", "pagead2.googlesyndication.com", "adsystem.com",
        "adnxs.com", "adsrvr.org", "popads.net", "popcash.net", "propellerads.com",
        "exoclick.com", "juicyads.com", "taboola.com", "outbrain.com",
        "mgid.com", "revcontent.com", "advertising.com", "rubiconproject.com",
        "pubmatic.com", "openx.net", "criteo.com", "smartadserver.com",
        "scorecardresearch.com", "quantserve.com", "hotjar.com", "clarity.ms",
        "adsterra.com", "hilltopads.net", "clickadu.com", "monetag.com",
        "amazon-adsystem.com", "imasdk.googleapis.com", "pubads.g.doubleclick.net",
        "securepubads.g.doubleclick.net", "moatads.com", "branch.io", "app.link",
        "adjust.com", "appsflyer.com", "onelink.me"
    )

    private val blockedPathTokens = listOf(
        "/ads/", "/adserver", "/pagead/", "/popunder", "/banner_ad", "/video_ad",
        "/pre-roll", "/mid-roll", "/vast.xml", "/vmap.xml", "/doubleclick",
        "/api/stats/ads", "/ptracking", "/youtubei/v1/player/ad_break", "/get_midroll_"
    )

    fun isAdUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val lower = url.lowercase()
        val host = try { Uri.parse(lower).host ?: "" } catch (_: Exception) { "" }
        if (blockedHosts.any { host == it || host.endsWith(".$it") }) return true
        if (host.contains("googlevideo.com") && (lower.contains("&oad=") || lower.contains("&ctier=l") || lower.contains("adformat="))) return true
        return blockedPathTokens.any { lower.contains(it) }
    }

    fun extractYouTubeVideoId(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            val uri = Uri.parse(url)
            val host = (uri.host ?: "").lowercase()
            when {
                host.contains("youtu.be") -> uri.lastPathSegment?.takeIf { it.length == 11 }
                host.contains("youtube.com") -> uri.getQueryParameter("v")?.takeIf { it.length == 11 }
                    ?: uri.pathSegments.let { segs ->
                        val idx = segs.indexOfFirst { it == "shorts" || it == "embed" || it == "live" }
                        if (idx >= 0 && idx + 1 < segs.size) segs[idx + 1].takeIf { it.length == 11 } else null
                    }
                else -> null
            }
        } catch (_: Exception) { null }
    }

    fun isAppRedirectScheme(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val lower = url.lowercase()
        return lower.startsWith("intent://") || lower.startsWith("market://") ||
            lower.startsWith("hotstar://") || lower.startsWith("jiohotstar://") ||
            lower.startsWith("aha://") || lower.startsWith("sonyliv://") ||
            lower.startsWith("zee5://") || lower.contains("play.google.com/store/apps")
    }

    const val COSMETIC_AD_HIDE_JS = "(function(){var s=document.createElement('style');s.innerHTML=" +
        "'iframe[src*=ads],iframe[src*=doubleclick],div[id*=google_ads],div[class*=ad-banner]," +
        "div[class*=ad-overlay],div[class*=app-install],div[class*=open-in-app],div[id*=app-banner]," +
        ".smartbanner,.download-app-banner,.install-banner," +
        "ytd-ad-slot-renderer,ytd-promoted-sparkles-web-renderer,ytd-companion-slot-renderer," +
        ".ytp-ad-overlay-container,.ytp-ad-message-container,#masthead-ad{display:none!important;}';" +
        "document.head.appendChild(s);" +
        "if(location.hostname.indexOf('youtube.com')!==-1&&!window.__ocYtAdGuard){window.__ocYtAdGuard=true;" +
        "function killYtAds(){try{" +
        "document.querySelectorAll('ytd-ad-slot-renderer,ytd-promoted-sparkles-web-renderer,#player-ads,.ytp-ad-module,.ytp-ad-overlay-container').forEach(function(e){e.style.display='none';});" +
        "var skip=document.querySelector('.ytp-skip-ad-button,.ytp-ad-skip-button,.ytp-ad-skip-button-modern');" +
        "if(skip)skip.click();" +
        "var player=document.querySelector('.html5-video-player');var vid=document.querySelector('video');" +
        "if(player&&(player.classList.contains('ad-showing')||player.classList.contains('ad-interrupting'))&&vid){" +
        "vid.muted=true;if(isFinite(vid.duration)&&vid.duration>0)vid.currentTime=vid.duration;vid.playbackRate=16;}" +
        "else if(vid&&vid.playbackRate===16){vid.playbackRate=1;vid.muted=false;}" +
        "}catch(e){}}" +
        "setInterval(killYtAds,250);" +
        "try{new MutationObserver(killYtAds).observe(document.documentElement,{childList:true,subtree:true});}catch(e){}" +
        "}})();"

    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
}
