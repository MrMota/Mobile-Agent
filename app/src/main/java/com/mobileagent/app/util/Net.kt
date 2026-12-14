package com.mobileagent.app.util

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder

/** Plain HttpURLConnection helpers: downloads, page fetches, generic requests and a key-free web search. */
object Net {
    private const val UA = "Mozilla/5.0 (Linux; Android 14) MobileAgent/1.0"

    private fun connect(url: String, method: String = "GET", headers: Map<String, String> = emptyMap(), body: String? = null): HttpURLConnection {
        var current = url
        repeat(8) {
            val conn = URL(current).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 20_000
            conn.readTimeout = 120_000
            conn.requestMethod = method
            conn.setRequestProperty("User-Agent", UA)
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (body != null && method != "GET") {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            if (code in 300..399 && method == "GET") {
                val loc = conn.getHeaderField("Location") ?: return conn
                current = URL(URL(current), loc).toString()
                conn.disconnect()
            } else {
                return conn
            }
        }
        throw IOException("Too many redirects")
    }

    data class Download(val file: File, val bytes: Long, val contentType: String?)

    fun download(url: String, dest: File, onProgress: (Long, Long) -> Unit = { _, _ -> }): Download {
        val conn = connect(url)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code for $url")
            val total = conn.contentLengthLong
            var target = dest
            if (dest.isDirectory) {
                val fromHeader = conn.getHeaderField("Content-Disposition")
                    ?.let { Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?").find(it)?.groupValues?.get(1) }
                val fromUrl = URL(conn.url.toString()).path.substringAfterLast('/')
                val name = (fromHeader ?: fromUrl).let { URLDecoder.decode(it, "UTF-8") }.ifBlank { "download.bin" }
                target = File(dest, name)
            }
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".part")
            var done = 0L
            conn.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var lastReport = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (done - lastReport > 512 * 1024) {
                            lastReport = done
                            onProgress(done, total)
                        }
                    }
                }
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) throw IOException("Could not save ${target.path}")
            return Download(target, done, conn.contentType)
        } finally {
            conn.disconnect()
        }
    }

    data class Response(val code: Int, val contentType: String, val body: String, val headers: String)

    fun request(url: String, method: String = "GET", headers: Map<String, String> = emptyMap(), body: String? = null, maxChars: Int = 40_000): Response {
        val conn = connect(url, method.uppercase(), headers, body)
        try {
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = stream?.bufferedReader()?.use { r ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                while (sb.length < maxChars) {
                    val n = r.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                }
                sb.toString()
            } ?: ""
            val hdrs = conn.headerFields.entries
                .filter { it.key != null }
                .joinToString("\n") { "${it.key}: ${it.value.joinToString(", ")}" }
            return Response(code, conn.contentType ?: "", text, hdrs)
        } finally {
            conn.disconnect()
        }
    }

    fun htmlToText(html: String): String {
        var s = html
        s = s.replace(Regex("(?is)<(script|style|noscript|svg|head)[^>]*>.*?</\\1>"), " ")
        s = s.replace(Regex("(?i)<br\\s*/?>"), "\n")
        s = s.replace(Regex("(?i)</(p|div|h[1-6]|li|tr|section|article|pre)>"), "\n")
        s = s.replace(Regex("(?i)<li[^>]*>"), "• ")
        s = s.replace(Regex("(?s)<[^>]+>"), " ")
        s = s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'").replace("&#x27;", "'")
        s = s.replace(Regex("[ \\t\\x0B\\f\\r]+"), " ")
        s = s.replace(Regex("\\n\\s*\\n+"), "\n\n")
        return s.trim()
    }

    data class SearchHit(val title: String, val url: String, val snippet: String)

    fun webSearch(query: String, max: Int = 8): List<SearchHit> {
        val url = "https://html.duckduckgo.com/html/?q=" + URLEncoder.encode(query, "UTF-8")
        val html = request(url, maxChars = 400_000).body
        val hits = mutableListOf<SearchHit>()
        val linkRe = Regex("(?s)<a[^>]+class=\"result__a\"[^>]+href=\"([^\"]+)\"[^>]*>(.*?)</a>")
        val snippetRe = Regex("(?s)class=\"result__snippet\"[^>]*>(.*?)</a>")
        val snippets = snippetRe.findAll(html).map { htmlToText(it.groupValues[1]) }.toList()
        linkRe.findAll(html).forEachIndexed { i, m ->
            if (hits.size >= max) return@forEachIndexed
            var href = m.groupValues[1].replace("&amp;", "&")
            val uddg = Regex("uddg=([^&]+)").find(href)?.groupValues?.get(1)
            if (uddg != null) href = URLDecoder.decode(uddg, "UTF-8")
            if (href.startsWith("//")) href = "https:$href"
            if (href.contains("duckduckgo.com/y.js")) return@forEachIndexed
            hits.add(SearchHit(htmlToText(m.groupValues[2]), href, snippets.getOrElse(i) { "" }))
        }
        return hits
    }
}
