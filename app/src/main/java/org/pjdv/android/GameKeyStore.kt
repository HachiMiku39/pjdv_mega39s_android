package org.pjdv.android

import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.io.InputStream

/** Private input to the embedded core. A rejected replacement preserves the working copy. */
internal object GameKeyStore {
    private const val limit = 4 * 1024 * 1024
    private val headerKey = Regex("""(?im)^\s*header_key\s*=\s*[0-9a-f]{64}[ \t]*\r?$""")

    @Synchronized
    fun install(root: File, input: InputStream) {
        val bytes = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (bytes.size() > limit - count) throw IOException("Key file exceeds size limit")
            bytes.write(buffer, 0, count)
        }
        if (!headerKey.containsMatchIn(bytes.toString("US-ASCII"))) throw IOException("Invalid key file")
        val dir = File(root, "keys")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create key directory")
        val target = AtomicFile(File(dir, "prod.keys"))
        val output = target.startWrite()
        try {
            bytes.writeTo(output)
            target.finishWrite(output)
        } catch (e: Throwable) {
            target.failWrite(output)
            throw e
        }
    }
}
