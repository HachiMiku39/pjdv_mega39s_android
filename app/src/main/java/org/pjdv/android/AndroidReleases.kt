package org.pjdv.android

import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

internal const val UPDATE_REPO = "HachiMiku39/pjdv_mega39s_android"
internal const val RELEASES_PAGE = "https://github.com/$UPDATE_REPO/releases"
internal const val RELEASES_FEED = "https://api.github.com/repos/$UPDATE_REPO/releases?per_page=30"

internal data class AndroidRelease(val tag: String, val apk: String) {
    val page get() = "$RELEASES_PAGE/tag/$tag"
    val download get() = "$RELEASES_PAGE/download/$tag/$apk"
    fun readme(chinese: Boolean) = "https://raw.githubusercontent.com/$UPDATE_REPO/$tag/" +
        if (chinese) "README.md" else "README.en.md"
}

// Numeric components avoid preview9-bench1 superseding preview10 when GitHub
// lists an edited or republished release first. A final release wins over its previews.
internal object ReleaseParser {
    private val tagPattern = Regex(
        """v?(\d{1,6})\.(\d{1,6})\.(\d{1,6})(?:-(alpha|preview|beta|rc)(\d{1,6})(?:-bench(\d{1,6}))?)?"""
    )
    private val stages = listOf("alpha","preview","beta","rc","")
    private fun version(tag: String): List<Int>? {
        val g = tagPattern.matchEntire(tag)?.groupValues ?: return null
        return listOf(g[1].toInt(),g[2].toInt(),g[3].toInt(),stages.indexOf(g[4]),
            g[5].toIntOrNull() ?: 0,g[6].toIntOrNull() ?: 0)
    }

    fun latest(json: String, installed: String, sidecar: Boolean): AndroidRelease? {
        val current = version(installed) ?: throw IOException("Unrecognized app version")
        var best = current
        var result: AndroidRelease? = null
        val list = JSONArray(json)
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (item.optBoolean("draft",true)) continue
            val tag = item.optString("tag_name")
            val next = version(tag) ?: continue
            val diff = next.indices.firstOrNull { next[it] != best[it] } ?: continue
            if (next[diff] <= best[diff]) continue
            val number = tag.removePrefix("v")
            val suffix = if (sidecar) "sidecar" else "integrated"
            val names = buildList {
                add("PJDV-M39-Android-$number-$suffix.apk")
                if (number == "0.1.0-preview9-bench1") add("PJDV-M39-preview9-bench1-$suffix.apk")
            }
            val assets = item.optJSONArray("assets") ?: continue
            // Build the URL ourselves. Release bodies, links and filenames never supply a host.
            val release = names.firstNotNullOfOrNull { name ->
                val expected = AndroidRelease(tag,name)
                expected.takeIf {
                    (0 until assets.length()).any { index ->
                        val a = assets.optJSONObject(index) ?: return@any false
                        a.optString("name") == name && a.optString("state") == "uploaded" &&
                            a.optLong("size",0) > 0 && a.optString("browser_download_url") == expected.download
                    }
                }
            } ?: continue
            best = next
            result = release
        }
        return result
    }

    // Only the matching README section. Render as inert text with the original wording.
    fun notes(readme: String, tag: String): String? {
        if (version(tag) == null) return null
        val title = Regex("""^##\s+Android\s+v?""" + Regex.escape(tag.removePrefix("v")) +
            """(?:\s+.*)?$""")
        val lines = readme.lineSequence().toList()
        val start = lines.indexOfFirst { title.matches(it.trim()) }
        if (start < 0) return null
        val section = lines.drop(start+1).takeWhile { !it.startsWith("## ") && !it.startsWith("# ") }
            .joinToString("\n").trim()
        return section.replace(Regex("""\[([^\]\n]+)]\([^\n)]*\)"""), "$1")
            .replace("**","").replace("`","").takeIf { it.isNotBlank() }
    }
}

internal data class ReleaseResponse(val body: String, val etag: String? = null)

internal object ReleaseHttp {
    fun fetch(url: String, previous: ReleaseResponse? = null): ReleaseResponse {
        val request = URL(url).openConnection() as HttpURLConnection
        try {
            request.instanceFollowRedirects = false
            request.useCaches = false
            request.connectTimeout = 4500
            request.readTimeout = 6000
            request.setRequestProperty("User-Agent","PJDV-M39-Android")
            request.setRequestProperty("Accept",if (url == RELEASES_FEED) "application/vnd.github+json" else "text/plain")
            previous?.etag?.let { request.setRequestProperty("If-None-Match",it) }
            when (request.responseCode) {
                304 -> return previous ?: throw IOException("No cached response")
                200 -> Unit
                else -> throw IOException("Release unavailable")
            }
            val limit = if (url == RELEASES_FEED) 2 * 1024 * 1024 else 256 * 1024
            if (request.contentLengthLong > limit) throw IOException("Response too large")
            val bytes = ByteArrayOutputStream()
            val deadline = System.nanoTime() + 8_000_000_000L
            request.inputStream.use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val count = input.read(buf)
                    if (count == -1) break
                    if (bytes.size() + count > limit || System.nanoTime() > deadline)
                        throw IOException("Response limit")
                    bytes.write(buf,0,count)
                }
            }
            return ReleaseResponse(bytes.toString("UTF-8"),request.getHeaderField("ETag"))
        } finally {
            request.disconnect()
        }
    }
}
