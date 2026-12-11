package org.pjdv.android

import android.content.Context
import android.util.Log
import org.yuzu.yuzu_emu.NativeLibrary
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** Optional private USB test fixture. Run before the diagnostic guest opens its save. */
internal object QaSongSeed {
    fun install(context: Context, profile: File, title: Long) {
        val seed = context.cacheDir.toPath().toRealPath().resolve("pjdv-qa-song")
        val marker = seed.resolve("enabled")
        if (!Files.isRegularFile(marker, NOFOLLOW_LINKS)) return
        check(seed == seed.toRealPath() && Files.size(marker) == 1L && Files.readAllBytes(marker)[0] == 49.toByte())
        check(android.app.Application.getProcessName() == context.packageName + ":eden_test")
        val root = profile.toPath().toRealPath()
        check(root.parent == context.filesDir.toPath().toRealPath().resolve("EdenM39AutoPlay"))
        check(UUID.fromString(root.fileName.toString()).toString() == root.fileName.toString())
        check(Files.isRegularFile(root.resolve(".pjdv-autoplay-v1"), NOFOLLOW_LINKS))
        // The native profile manager selects the same account as the game. A brand new
        // isolated session can receive a different UUID on every launch.
        val relative = NativeLibrary.getSavePath(title.toString()).removePrefix("/")
        check(Regex("user/save/0000000000000000/[A-F0-9]{32}/0100F3100DA46000").matches(relative))
        val destination = root.resolve("nand").resolve(relative)
        Files.createDirectories(destination)
        check(destination == destination.toRealPath())
        val source = listOf("sys.dat" to 0x15264cL, "pl.dat" to 195768L)
        for ((name, length) in source) {
            val file = seed.resolve(name)
            check(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) == length)
        }
        // No guest can observe the pair until this method returns. A failure aborts
        // the diagnostic launch and its disposable profile is retired as a whole.
        for ((name, length) in source) {
            val tmp = Files.createTempFile(destination, ".qa-", ".tmp")
            try {
                Files.copy(seed.resolve(name), tmp, REPLACE_EXISTING)
                check(Files.size(tmp) == length)
                Files.move(tmp, destination.resolve(name), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(tmp)
            }
        }
        Log.i("PJDVEden", "event=qa_song_seed profile=isolated files=2")
    }
}
