package org.yuzu.yuzu_emu

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.view.Surface
import androidx.annotation.Keep
import org.pjdv.android.EdenGameActivity
import java.lang.ref.WeakReference

/** The fixed core's Android JNI ABI; each session only exposes its one granted XCI. */
@Keep object NativeLibrary {
    private class Binding(val resolver: ContentResolver, val uri: Uri, val name: String, val size: Long,
                          val activity: WeakReference<EdenGameActivity>)
    @Volatile private var bound: Binding? = null

    fun bind(activity: EdenGameActivity, uri: Uri) {
        check(uri.scheme == "content")
        val resolver = activity.contentResolver
        val (name, size) = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) to (if (cursor.isNull(1)) -1L else cursor.getLong(1)) else null
        } ?: error("XCI document metadata unavailable")
        val length = if (size >= 0) size else resolver.openFileDescriptor(uri, "r")!!.use { it.statSize }
        require(length > 0 && name.endsWith(".xci", true))
        bound = Binding(activity.applicationContext.contentResolver, uri, name, length, WeakReference(activity))
    }
    fun activity() = bound?.activity?.get()
    fun release(owner: EdenGameActivity) { if (activity() === owner) bound = null }
    private fun selected(path: String?) = bound?.takeIf { it.uri.toString() == path }

    @JvmStatic fun openContentUri(path: String?, mode: String?): Int {
        val b = selected(path) ?: return -1
        if (mode != "r") return -1
        return try { b.resolver.openFileDescriptor(b.uri, "r")?.use { it.detachFd() } ?: -1 }
        catch (_: Exception) { -1 }
    }
    @JvmStatic fun exists(path: String?) = selected(path) != null
    @JvmStatic fun getSize(path: String?) = selected(path)?.size ?: 0L
    @JvmStatic fun getFilename(path: String?) = selected(path)?.name.orEmpty()
    @JvmStatic fun getFileExtension(path: String?) = if (selected(path) != null) "xci" else ""
    @JvmStatic fun getParentDirectory(path: String?) = selected(path)?.uri?.toString().orEmpty()
    @JvmStatic fun isDirectory(@Suppress("UNUSED_PARAMETER") path: String?) = false
    @JvmStatic fun copyFileToStorage(@Suppress("UNUSED_PARAMETER") source: String?,
                                      @Suppress("UNUSED_PARAMETER") destination: String?) = false
    @JvmStatic fun exitEmulationActivity(code: Int) { activity()?.onCoreExit(code) }
    @JvmStatic fun onEmulationStopped(code: Int) { activity()?.onCoreExit(code) }
    @JvmStatic fun onEmulationStarted() { activity()?.onCoreStarted() }
    @JvmStatic fun onProgramChanged(index: Int) { activity()?.onProgramChange(index) }
    @JvmStatic fun openExternalUrl(@Suppress("UNUSED_PARAMETER") url: String?) = Unit
    @JvmStatic fun clearChat() = Unit
    @JvmStatic fun addNetPlayMessage(@Suppress("UNUSED_PARAMETER") type: Int, @Suppress("UNUSED_PARAMETER") message: String?) = Unit

    external fun setAppDirectory(directory: String)
    external fun getSavePath(programId: String): String
    external fun initializeGpuDriver(hook: String, customDir: String, customName: String, redirect: String)
    external fun initializeSystem(reload: Boolean)
    external fun reloadKeys(): Boolean
    external fun run(path: String, programIndex: Int, frontendInitiated: Boolean)
    external fun surfaceChanged(surface: Surface)
    external fun surfaceDestroyed()
    external fun isRunning(): Boolean
    external fun isPaused(): Boolean
    external fun pauseEmulation()
    external fun unpauseEmulation()
    external fun stopEmulation()
    external fun getPerfStats(): DoubleArray
    external fun submitInlineKeyboardText(text: String)
    external fun submitInlineKeyboardInput(key: Int)
}
