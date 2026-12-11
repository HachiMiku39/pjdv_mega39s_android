package org.pjdv.android

import android.app.Application
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import org.json.JSONObject

internal object NativePreview {
    init { System.loadLibrary("pjdv_preview") }
    external fun cacheGuestShaderPair(kind: Int, vertex: ByteArray?, fragment: ByteArray?, constants: ByteArray?): Boolean
    external fun create(cacheDirectory: String, appVersion: String, autoManage: Boolean): Long
    external fun cacheAction(handle: Long, action: Int, fingerprint: String?, autoManage: Boolean)
    external fun surface(handle: Long, generation: Long, surface: Surface?, width: Int, height: Int)
    external fun running(handle: Long, enabled: Boolean)
    external fun status(handle: Long): String
    external fun retired(handle: Long, generation: Long): Boolean
    external fun destroy(handle: Long)
}

internal data class Diagnostics(
    val state: String = "waiting",
    val gpu: String = "",
    val driver: Long = 0,
    val api: String = "",
    val validation: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val frames: Long = 0,
    val message: String = "",
    val pipelineCacheState: String = "waiting",
    val pipelineWarmupDone: Int = 0,
    val pipelineWarmupTotal: Int = 2,
    val pipelineCacheBytes: Long = 0,
    val pipelineErrorSerial: Long = 0,
    val pipelineErrorStep: String = "",
    val pipelineErrorCode: Int = 0,
    val pipelineWarmupBusy: Boolean = false,
    val gameFrames: Long = 0
) {
    companion object {
        fun from(json: String): Diagnostics {
            val obj = JSONObject(json)
            return Diagnostics(obj.optString("state", "waiting"), obj.optString("gpu"),
                obj.optLong("driver"), obj.optString("api"), obj.optBoolean("validation"),
                obj.optInt("width"), obj.optInt("height"), obj.optLong("frames"), obj.optString("message"),
                obj.optString("pipelineCacheState", "waiting"), obj.optInt("pipelineWarmupDone"),
                obj.optInt("pipelineWarmupTotal", 2), obj.optLong("pipelineCacheBytes"), obj.optLong("pipelineErrorSerial"),
                obj.optString("pipelineErrorStep"), obj.optInt("pipelineErrorCode"), obj.optBoolean("pipelineWarmupBusy"), obj.optLong("gameFrames"))
        }
    }
}

internal data class FoldGeometry(
    val left: Int, val top: Int, val right: Int, val bottom: Int,
    val horizontal: Boolean, val separating: Boolean, val halfOpen: Boolean
)

internal data class Contact(val id: Int, val x: Float, val y: Float)
internal data class SurfaceBinding(val generation: Long, val texture: SurfaceTexture, val surface: Surface)

/** Calls arrive on the main looper. Vulkan owns a render thread for the lifetime of this ViewModel. */
class PreviewSession(application: Application) : AndroidViewModel(application) {
    private val cacheOptions = application.getSharedPreferences("shader_cache", 0)
    @Suppress("DEPRECATION")
    private val version = application.packageManager.getPackageInfo(application.packageName, 0)
    private val handle = NativePreview.create(application.cacheDir.absolutePath,
        "${application.packageName}/${version.versionName}/${version.longVersionCode}",
        cacheOptions.getBoolean("auto_manage", true))

    internal val guestOutputHandle: Long get() = handle

    fun preparePipelineCache() = NativePreview.cacheAction(handle, 5, null, false)
    fun rebuildPipelineCache() = NativePreview.cacheAction(handle, 2, null, false)
    fun clearPipelineCache() = NativePreview.cacheAction(handle, 1, null, false)

    fun setPipelineManifest(fingerprint: String) {
        require(fingerprint == "host-only" || fingerprint.matches(Regex("[0-9a-f]{64}")))
        NativePreview.cacheAction(handle, 3, fingerprint, false)
    }

    fun setPipelineAutoManage(enabled: Boolean) {
        cacheOptions.edit().putBoolean("auto_manage", enabled).apply()
        NativePreview.cacheAction(handle, 4, null, enabled)
    }
    private var nextGeneration = 0L
    private var active: SurfaceBinding? = null
    private var cleared = false
    private var resumed = false
    private var foldKnown = false
    private var size = 0 to 0

    internal var diagnostics by mutableStateOf(Diagnostics(if (handle == 0L) "unsupported" else "waiting"))
        private set
    internal var contacts by mutableStateOf(emptyList<Contact>())
        private set
    internal var lastTap by mutableStateOf<Contact?>(null)
        private set
    internal var fold by mutableStateOf<FoldGeometry?>(null)
        private set
    var playing by mutableStateOf(false)
        private set
    var everStarted by mutableStateOf(false)
        private set
    var hasSurface by mutableStateOf(false)
        private set

    internal fun updateInformation() {
        if (cleared || handle == 0L) return
        diagnostics = Diagnostics.from(NativePreview.status(handle))
        if (diagnostics.state == "unsupported" && playing) pause()
    }

    internal fun onForeground(value: Boolean) {
        resumed = value
        if (!value) pause()
    }

    internal fun posture(value: FoldGeometry?) {
        if (foldKnown && value != fold) pause()
        fold = value
        foldKnown = true
    }

    internal fun attach(texture: SurfaceTexture, width: Int, height: Int): SurfaceBinding {
        // A new view can be attached before the old view receives its destruction callback.
        if (active != null) pause()
        val binding = SurfaceBinding(++nextGeneration, texture, Surface(texture))
        active = binding
        size = width to height
        NativePreview.surface(handle, binding.generation, binding.surface, width, height)
        hasSurface = width > 0 && height > 0
        return binding
    }

    internal fun resize(binding: SurfaceBinding, width: Int, height: Int) {
        if (cleared || active !== binding || size == (width to height)) return
        pause()
        size = width to height
        hasSurface = width > 0 && height > 0
        NativePreview.surface(handle, binding.generation, binding.surface, width, height)
    }

    internal fun detach(binding: SurfaceBinding) {
        if (active === binding) {
            pause()
            active = null
            hasSurface = false
        }
        if (!cleared) NativePreview.surface(handle, binding.generation, null, 0, 0)
        // TextureView transferred ownership to us. Keep both Java objects alive until the
        // rendering worker has retired this window, including any queued GPU presentation.
        val main = Handler(Looper.getMainLooper())
        main.post(object : Runnable {
            override fun run() {
                if (NativePreview.retired(handle, binding.generation)) {
                    binding.surface.release()
                    binding.texture.release()
                } else {
                    main.postDelayed(this, 32)
                }
            }
        })
    }

    fun play() {
        if (cleared || !resumed || !hasSurface || handle == 0L || diagnostics.state == "unsupported") return
        playing = true
        everStarted = true
        NativePreview.running(handle, true)
    }

    fun pause() {
        contacts = emptyList()
        lastTap = null
        if (!playing) return
        playing = false
        if (!cleared) NativePreview.running(handle, false)
    }

    internal fun setContacts(value: List<Contact>) {
        contacts = if (playing) value else emptyList()
    }

    internal fun registerTap(contact: Contact) {
        if (playing) lastTap = contact
    }

    override fun onCleared() {
        pause()
        cleared = true
        NativePreview.destroy(handle)
        Log.i("PJDV.Host", "Preview session released")
    }
}
