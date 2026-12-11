package org.pjdv.android

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.OpenableColumns
import java.io.DataInputStream
import java.io.IOException
import java.util.Locale

internal enum class GameFileKind { Xci, Catalog, Movie }
internal data class GameFileRequest(val kind: GameFileKind, val sequence: Long)
internal data class OpenGameFile(val kind: GameFileKind, val uri: Uri)

private val movieName = Regex(
    """(?:MEGA39sOP|SEGAlogo[\w .-]*|pv_[0-9]+(?:_[a-z0-9]+)*)\.mp4""",
    RegexOption.IGNORE_CASE
)

// Use document metadata, since a provider URI may end with an opaque database ID.
// Only the URI actually granted by the sender is inspected (no file:// or sibling lookups).
internal fun Context.externalGameFile(intent: Intent): OpenGameFile? {
    val uri = intent.data ?: return null
    val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
    if (intent.action != Intent.ACTION_VIEW || uri.scheme != ContentResolver.SCHEME_CONTENT ||
        uri.authority.isNullOrEmpty() || intent.flags and read == 0 ||
        checkUriPermission(uri, Process.myPid(), Process.myUid(), read) != PackageManager.PERMISSION_GRANTED) return null

    val display = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: return null
    if (display.isBlank() || display.length > 255 || display.any { it == '/' || it == '\\' || it.isISOControl() }) return null
    val kind = when {
        display.endsWith(".xci", ignoreCase = true) && display.length > 4 -> GameFileKind.Xci
        display.equals("pv_db.txt", ignoreCase = true) -> GameFileKind.Catalog
        movieName.matches(display) -> GameFileKind.Movie
        else -> return null
    }
    val types = listOfNotNull(contentResolver.getType(uri), intent.type)
    if (!types.all { raw ->
            when (raw.substringBefore(';').trim().lowercase(Locale.ROOT)) {
                "", "*/*", "application/octet-stream" -> true
                "text/plain" -> kind == GameFileKind.Catalog
                "video/mp4", "application/mp4" -> kind == GameFileKind.Movie
                "application/x-nx-xci", "application/x-xci", "application/x-nintendo-switch-xci",
                "application/vnd.nintendo.switch.xci" -> kind == GameFileKind.Xci
                else -> false
            }
        }) return null

    if (kind == GameFileKind.Movie) {
        val stream = contentResolver.openInputStream(uri) ?: throw IOException()
        val signature = ByteArray(8)
        stream.use { DataInputStream(it).readFully(signature) }
        if (!signature.copyOfRange(4, 8).contentEquals("ftyp".toByteArray(Charsets.US_ASCII))) return null
    }
    return OpenGameFile(kind, uri)
}
