package org.pjdv.android

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

private const val PREVIOUS = "0.1.0-preview14"
private const val CURRENT = "0.1.0-preview15"
private const val BENCH = "0.1.0-preview9-bench1"

private fun release(version: String, edition: String = "integrated", draft: Boolean = false,
                    size: Long = 4096, state: String = "uploaded", url: String? = null): JSONObject {
    val tag = "v$version"
    val file = if (version == BENCH) "PJDV-M39-preview9-bench1-$edition.apk"
               else "PJDV-M39-Android-$version-$edition.apk"
    val asset = JSONObject().put("name",file).put("size",size).put("state",state)
        .put("browser_download_url",url ?: "$RELEASES_PAGE/download/$tag/$file")
    return JSONObject().put("tag_name",tag).put("draft",draft).put("prerelease",version.contains("-"))
        .put("assets",JSONArray().put(asset))
}

private fun feed(vararg items: JSONObject) = JSONArray().apply { items.forEach { put(it) } }.toString()

fun main(args: Array<String>) {
    val shuffled = feed(release(BENCH),release(CURRENT),release(PREVIOUS),release("0.1.0-preview16","sidecar"))
    val normal = checkNotNull(ReleaseParser.latest(shuffled,PREVIOUS,false))
    check(normal.tag == "v$CURRENT" && normal.apk.endsWith("-integrated.apk"))
    check(ReleaseParser.latest(shuffled,CURRENT,false) == null)
    check(ReleaseParser.latest(shuffled,"0.2.0",true) == null)
    val side = checkNotNull(ReleaseParser.latest(shuffled,CURRENT,true))
    check(side.tag == "v0.1.0-preview16" && side.download.endsWith("-sidecar.apk"))
    check(ReleaseParser.latest(feed(release(BENCH)),"0.1.0-preview9",false)?.tag == "v$BENCH")
    check(ReleaseParser.latest(feed(release(BENCH),release(PREVIOUS)),BENCH,false)?.tag == "v$PREVIOUS")
    check(ReleaseParser.latest(feed(release("0.1.0"),release("0.1.0-rc20")),CURRENT,false)?.tag == "v0.1.0")
    check(ReleaseParser.latest(feed(release("0.1.1-preview1")), "0.1.0",false)?.tag == "v0.1.1-preview1")
    val unsafe = feed(release("0.2.0",draft=true),release("0.3.0",state="new"),
        release("0.4.0",size=0),release("0.5.0",url="https://example.org/bad.apk"),
        release("0.6.0/../../bad"),release("0.7.0","sidecar"),release("0.8.0","test"),JSONObject())
    check(ReleaseParser.latest(unsafe,PREVIOUS,false) == null)
    check(runCatching { ReleaseParser.latest("<html>",CURRENT,false) }.isFailure)
    check(ReleaseParser.notes("## Android 0.1.0-preview150\nwrong",normal.tag) == null)
    check(ReleaseParser.notes("## Android $CURRENT\n\n## Older\nwrong",normal.tag) == null)
    check(ReleaseParser.notes("## Android v$CURRENT\r\n**OK** [name](https://example.org)\r\n## Other\r\nX",
        normal.tag) == "OK name")
    for (cn in listOf(true,false)) {
        val path = if (cn) "README.md" else "README.en.md"
        check(normal.readme(cn).endsWith("/v$CURRENT/$path"))
        val content = File(path).readText()
        val notes = checkNotNull(ReleaseParser.notes(content,normal.tag))
        val expected = content.substringAfter("## Android $CURRENT\n").substringBefore("\n## ").trim()
        check(notes == expected && notes.contains("410") && notes.contains("0.24%") && notes.contains("PV 1380"))
        check(!notes.contains("Future Tone HD") && !notes.contains("GameBanana"))
        check(ReleaseParser.notes(content,"v$PREVIOUS")?.contains("Future Tone HD") == true)
    }
    val candidate = release(CURRENT)
    candidate.getJSONArray("assets").put(release(CURRENT, "sidecar").getJSONArray("assets").getJSONObject(0))
    for (isSide in listOf(false, true)) {
        val result = checkNotNull(ReleaseParser.latest(feed(candidate), PREVIOUS, isSide))
        val edition = if (isSide) "sidecar" else "integrated"
        check(result.apk == "PJDV-M39-Android-$CURRENT-$edition.apk")
        check(ReleaseParser.latest(feed(candidate), CURRENT, isSide) == null)
        System.getenv("CANDIDATE_DIR")?.let { dir -> check(File(dir, result.apk).length() > 0L) }
    }
    check(ReleaseParser.latest(feed(release(CURRENT, "styles")), PREVIOUS, false) == null)
    println("PASS local version ordering, edition selection, invalid releases and both README sections")
    if ("--live" in args) {
        val data = ReleaseHttp.fetch(RELEASES_FEED)
        val revalidated = ReleaseHttp.fetch(RELEASES_FEED,data)
        println("GitHub feed ETag present=${data.etag != null}, HTTP 304=${data === revalidated}")
        for (isSide in listOf(false,true)) {
            val r = checkNotNull(ReleaseParser.latest(revalidated.body,PREVIOUS,isSide))
            check(r.apk.endsWith(if (isSide) "-sidecar.apk" else "-integrated.apk"))
            println("GitHub upgrade from $PREVIOUS: ${r.apk}")
            if (!isSide) for (cn in listOf(true,false)) {
                val body = ReleaseHttp.fetch(r.readme(cn)).body
                val section = checkNotNull(ReleaseParser.notes(body,r.tag))
                println("GitHub ${r.tag} ${if (cn) "zh" else "en"} README: ${section.length} characters")
            }
        }
        println("PASS read-only GitHub checks")
    }
}
