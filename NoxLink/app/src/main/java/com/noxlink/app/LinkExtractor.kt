package com.noxlink.app

import java.net.HttpURLConnection
import java.net.URL

/**
 * Paylaşım linklerinden (TikTok, Instagram, Twitter/X gibi platformlarda
 * kullanıcının gördüğü sayfa linki) doğrudan indirilebilir medya URL'sini
 * çıkarır. DownloadManager, HTML sayfası linklerini indiremez (sayfanın
 * kendisini indirir, videoyu değil) — bu yüzden önce sayfayı çekip içindeki
 * gerçek medya URL'sini bulmamız gerekiyor.
 *
 * Her platform kendi HTML/JSON yapısını kullandığı için ayrı, platforma özel
 * bir extractor fonksiyonu var. Tanınmayan bir platform için genel bir
 * "og:video" meta-tag fallback'i denenir (birçok site paylaşım önizlemesi
 * için bu standardı kullanır), o da bulamazsa orijinal URL değişmeden
 * kullanılır (mevcut davranış korunur).
 */
object LinkExtractor {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private const val CONNECT_TIMEOUT_MS = 8000
    private const val READ_TIMEOUT_MS    = 8000

    /**
     * Verilen sayfa URL'sinden gerçek medya URL'sini çıkarmayı dener.
     * Bu fonksiyon AĞ ÇAĞRISI yapar — çağıran taraf ana thread dışında
     * (arka plan thread'inde) çağırmalı.
     *
     * @return çıkarılan medya URL'si, bulunamazsa orijinal [pageUrl]
     */
    fun resolveMediaUrl(pageUrl: String): String {
        return try {
            when {
                isTikTok(pageUrl)    -> extractTikTok(pageUrl)    ?: pageUrl
                isInstagram(pageUrl) -> extractInstagram(pageUrl) ?: pageUrl
                isTwitter(pageUrl)   -> extractTwitter(pageUrl)   ?: pageUrl
                isFacebook(pageUrl)  -> extractFacebook(pageUrl)  ?: pageUrl
                isReddit(pageUrl)    -> extractReddit(pageUrl)    ?: pageUrl
                isPinterest(pageUrl) -> extractPinterest(pageUrl) ?: pageUrl
                isYouTubeShorts(pageUrl) -> extractYouTubeShorts(pageUrl) ?: pageUrl
                isVimeo(pageUrl)      -> extractVimeo(pageUrl)      ?: pageUrl
                isTwitch(pageUrl)     -> extractTwitchClip(pageUrl) ?: pageUrl
                isThreads(pageUrl)    -> extractThreads(pageUrl)    ?: pageUrl
                isBluesky(pageUrl)    -> extractBluesky(pageUrl)    ?: pageUrl
                isSoundCloud(pageUrl) -> extractSoundCloud(pageUrl) ?: pageUrl
                else                 -> extractGenericOgVideo(pageUrl) ?: pageUrl
            }
        } catch (_: Exception) {
            // Ağ hatası, timeout, format değişikliği vb. — sessizce orijinal
            // URL'ye geri dön. startDownload() zaten kendi try/catch'ine
            // sahip, burada exception'ı yutup normal akışa devam etmek en
            // güvenlisi (extractor başarısız olursa kullanıcı en azından
            // eski davranışı — direkt indirme denemesini — alır).
            pageUrl
        }
    }

    private fun isTikTok(url: String)    = url.contains("tiktok.com", ignoreCase = true)
    private fun isInstagram(url: String) = url.contains("instagram.com", ignoreCase = true)
    private fun isTwitter(url: String)   =
        url.contains("twitter.com", ignoreCase = true) || url.contains("x.com", ignoreCase = true)
    private fun isFacebook(url: String)  =
        url.contains("facebook.com", ignoreCase = true) || url.contains("fb.watch", ignoreCase = true)
    private fun isReddit(url: String)    = url.contains("reddit.com", ignoreCase = true)
    private fun isPinterest(url: String) =
        url.contains("pinterest.com", ignoreCase = true) || url.contains("pin.it", ignoreCase = true)
    private fun isYouTubeShorts(url: String) =
        url.contains("youtube.com/shorts", ignoreCase = true) || url.contains("youtu.be", ignoreCase = true)
    private fun isVimeo(url: String)     = url.contains("vimeo.com", ignoreCase = true)
    private fun isTwitch(url: String)    = url.contains("twitch.tv", ignoreCase = true) && url.contains("/clip")
    private fun isThreads(url: String)   = url.contains("threads.net", ignoreCase = true)
    private fun isBluesky(url: String)   = url.contains("bsky.app", ignoreCase = true)
    private fun isSoundCloud(url: String) = url.contains("soundcloud.com", ignoreCase = true)

    private fun fetchHtml(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.instanceFollowRedirects = true
        return try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    // --- TikTok -------------------------------------------------------
    // TikTok sayfası, sunucu tarafında render edilmiş bir JSON blob içinde
    // ("playAddr") gerçek CDN video linkini taşır. Kısa (vm.tiktok.com)
    // linkler otomatik olarak tam URL'ye yönlendirilir (fetchHtml zaten
    // takip ediyor). Max kalite: bitrateInfo dizisinde birden fazla
    // {Bitrate, PlayAddr.UrlList} varsa en yüksek Bitrate'li seçilir;
    // yoksa tekil playAddr'a düşülür.
    private fun extractTikTok(pageUrl: String): String? {
        val html = fetchHtml(pageUrl)
        val bitrateEntries = Regex("\"Bitrate\":(\\d+)[^}]*\"UrlList\":\\[\"(.*?)\"")
            .findAll(html).toList()
        if (bitrateEntries.isNotEmpty()) {
            val best = bitrateEntries.maxByOrNull { it.groupValues[1].toIntOrNull() ?: 0 }!!
            return unescapeJsonUrl(best.groupValues[2])
        }
        val match = Regex("\"playAddr\":\"(.*?)\"").find(html) ?: return null
        return unescapeJsonUrl(match.groupValues[1])
    }

    // --- Instagram ------------------------------------------------------
    // Instagram, video/reel sayfalarında og:video meta tag'ini genelde
    // dolduruyor; bulunamazsa aynı sayfadaki video_url JSON alanına düşer.
    private fun extractInstagram(pageUrl: String): String? {
        val html = fetchHtml(pageUrl)
        extractOgVideo(html)?.let { return it }
        val match = Regex("\"video_url\":\"(.*?)\"").find(html) ?: return null
        return unescapeJsonUrl(match.groupValues[1])
    }

    // --- Twitter / X ------------------------------------------------------
    // Twitter/X video URL'leri video.twimg.com altında, farklı bitrate'lerde
    // birden çok kez geçebilir; en yüksek bitrate'li .mp4'ü seçiyoruz.
    private fun extractTwitter(pageUrl: String): String? {
        val html = fetchHtml(pageUrl)
        val matches = Regex("\"(https://video\\.twimg\\.com/[^\"]+\\.mp4[^\"]*)\"").findAll(html)
            .map { it.groupValues[1] }
            .toList()
        if (matches.isEmpty()) return extractOgVideo(html)

        // URL içindeki /vid/<bitrate>x<height>/ deseninden bitrate'i çıkarıp
        // en yükseğini seç; desen bulunamazsa ilk eşleşmeyi kullan.
        val best = matches.maxByOrNull { url ->
            Regex("/vid/(\\d+)x\\d+/").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        }
        return (best ?: matches.first()).let { unescapeJsonUrl(it) }
    }

    // --- Facebook ---------------------------------------------------
    // Facebook video/reel sayfaları hd_src / sd_src JSON alanlarını
    // sunucu tarafında render eder; HD öncelikli.
    private fun extractFacebook(pageUrl: String): String? {
        val html = fetchHtml(pageUrl)
        Regex("\"hd_src\":\"(.*?)\"").find(html)?.let { return unescapeJsonUrl(it.groupValues[1]) }
        Regex("\"sd_src\":\"(.*?)\"").find(html)?.let { return unescapeJsonUrl(it.groupValues[1]) }
        return extractOgVideo(html)
    }

    // --- Reddit -------------------------------------------------------
    // v.redd.it videoları ses ve görüntüyü ayrı akış olarak sunar; burada
    // yalnızca görüntü akışını (fallback_url) çıkarıyoruz.
    private fun extractReddit(pageUrl: String): String? {
        val html = fetchHtml(pageUrl)
        Regex("\"fallback_url\":\"(.*?)\"").find(html)?.let { return unescapeJsonUrl(it.groupValues[1]) }
        return extractOgVideo(html)
    }

    // --- Pinterest ------------------------------------------------------
    private fun extractPinterest(pageUrl: String): String? {
        val html = fetchHtml(pageUrl)
        Regex("\"contentUrl\":\"(.*?\\.mp4.*?)\"").find(html)?.let { return unescapeJsonUrl(it.groupValues[1]) }
        return extractOgVideo(html)
    }

    // --- YouTube Shorts ---------------------------------------------
    // YouTube CDN linkleri (googlevideo.com) imzalı ve kısa ömürlüdür,
    // regex ile güvenilir çıkarılamaz. og:video de YouTube'da her zaman
    // gerçek medya değil embed player'a işaret eder; bu yüzden burada
    // extract etmiyoruz, orijinal sayfa linkini döndürüyoruz ki
    // DownloadManager en azından embed sayfasını indirmeye çalışsın.
    private fun extractYouTubeShorts(pageUrl: String): String? = null

    // --- Vimeo -------------------------------------------------------
    // config JSON'daki "progressive" dizisi {url, width, height, quality}
    // içerir; en yüksek height'lı akışı seçiyoruz (max kalite).
    private fun extractVimeo(pageUrl: String): String? {
        val html = fetchHtml(pageUrl)
        val entries = Regex("\\{\"url\":\"(.*?)\",\"quality\":\"[^\"]*\",\"cache_idx\":\"[^\"]*\",\"width\":(\\d+),\"height\":(\\d+)")
            .findAll(html).toList()
        val best = entries.maxByOrNull { it.groupValues[3].toIntOrNull() ?: 0 } ?: return extractOgVideo(html)
        return unescapeJsonUrl(best.groupValues[1])
    }

    // --- Twitch clip ---------------------------------------------------
    // GraphQL/embed sayfasındaki "qualities" dizisi {sourceURL, quality}
    // taşır; quality string'i ("1080", "720" vb.) sayısal olarak en
    // yüksek olan seçilir.
    private fun extractTwitchClip(pageUrl: String): String? {
        val html = fetchHtml(pageUrl)
        val entries = Regex("\"quality\":\"(\\d+)[^\"]*\",\"sourceURL\":\"(.*?)\"").findAll(html).toList()
        val best = entries.maxByOrNull { it.groupValues[1].toIntOrNull() ?: 0 } ?: return extractOgVideo(html)
        return unescapeJsonUrl(best.groupValues[2])
    }

    // --- Threads -------------------------------------------------------
    // Meta'nın Threads'i Instagram ile aynı altyapıyı paylaşıyor;
    // video_url JSON alanı aynı şekilde geçiyor.
    private fun extractThreads(pageUrl: String): String? {
        val html = fetchHtml(pageUrl)
        Regex("\"video_url\":\"(.*?)\"").find(html)?.let { return unescapeJsonUrl(it.groupValues[1]) }
        return extractOgVideo(html)
    }

    // --- Bluesky -------------------------------------------------------
    // Bluesky video CDN'i (video.bsky.app) playlist.m3u8 döndürür;
    // DownloadManager .m3u8 akışını indiremediği için burada yalnızca
    // og:video (varsa doğrudan mp4 önizleme) deneniyor, aksi halde
    // orijinal link bırakılıyor.
    private fun extractBluesky(pageUrl: String): String? {
        val html = fetchHtml(pageUrl)
        return extractOgVideo(html)
    }

    // --- SoundCloud (ses) ------------------------------------------
    // Progressive stream URL'si client_id gerektirir ve sayfa HTML'inde
    // doğrudan yok; hd/max kalite garantisi veremeyeceğimiz için burada
    // extract etmiyoruz, orijinal sayfa linkiyle devam ediliyor.
    private fun extractSoundCloud(pageUrl: String): String? = null

    // --- Genel fallback: bilinmeyen siteler için sırayla dene ---------
    // Platforma özel extractor yazılmamış herhangi bir site için, farklı
    // metadata standartlarını sırayla deniyoruz. Biri bulamazsa bir
    // sonrakine geçiliyor; hiçbiri bulamazsa orijinal link korunuyor.
    private fun extractGenericOgVideo(pageUrl: String): String? {
        val html = fetchHtml(pageUrl)
        extractOgVideo(html)?.let { return it }
        extractTwitterCardVideo(html)?.let { return it }
        extractJsonLdVideo(html)?.let { return it }
        extractHtmlVideoTag(html)?.let { return it }
        return null
    }

    // Açık Grafik (Open Graph): <meta property="og:video..." content="...">
    private fun extractOgVideo(html: String): String? {
        val patterns = listOf(
            "property=\"og:video:secure_url\"\\s+content=\"(.*?)\"",
            "property=\"og:video:url\"\\s+content=\"(.*?)\"",
            "property=\"og:video\"\\s+content=\"(.*?)\""
        )
        for (p in patterns) {
            Regex(p).find(html)?.let { return unescapeJsonUrl(it.groupValues[1]) }
        }
        return null
    }

    // Twitter Card: <meta name="twitter:player:stream" content="...">
    // Bazı siteler og:video yerine (veya ona ek olarak) yalnızca bunu koyar.
    private fun extractTwitterCardVideo(html: String): String? {
        val patterns = listOf(
            "name=\"twitter:player:stream\"\\s+content=\"(.*?)\"",
            "name=\"twitter:player\"\\s+content=\"(.*?)\""
        )
        for (p in patterns) {
            Regex(p).find(html)?.let { return unescapeJsonUrl(it.groupValues[1]) }
        }
        return null
    }

    // JSON-LD yapılandırılmış veri: <script type="application/ld+json">
    // içindeki VideoObject şemasının "contentUrl" alanı. Haber siteleri ve
    // bloglar SEO için bunu sıkça kullanır.
    private fun extractJsonLdVideo(html: String): String? =
        Regex("\"contentUrl\"\\s*:\\s*\"(.*?)\"").find(html)?.let { unescapeJsonUrl(it.groupValues[1]) }

    // Ham HTML <video>/<source> etiketi: hiçbir metadata standardı yoksa
    // sayfanın kendi video oynatıcısındaki doğrudan dosya linkine bakılır.
    private fun extractHtmlVideoTag(html: String): String? {
        val patterns = listOf(
            "<video[^>]*\\ssrc=\"(.*?)\"",
            "<source[^>]*\\ssrc=\"(.*?\\.mp4[^\"]*)\""
        )
        for (p in patterns) {
            Regex(p, RegexOption.IGNORE_CASE).find(html)?.let { return unescapeJsonUrl(it.groupValues[1]) }
        }
        return null
    }

    // JSON/HTML içinden çıkarılan URL'lerde \u0026 (&) ve \/ (/) gibi kaçış
    // dizileri kalabiliyor; indirmeden önce bunları normal karakterlere çevir.
    private fun unescapeJsonUrl(raw: String): String =
        raw.replace("\\u0026", "&").replace("\\/", "/")
}
