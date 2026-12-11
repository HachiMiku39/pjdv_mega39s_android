package org.pjdv.android

import android.app.Activity
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView

/** Drives the production JNI session with a real Android presentation surface. */
class RecoveryActivity : Activity(), SurfaceHolder.Callback {
    private var session = 0L
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = NativePreview.create(cacheDir.absolutePath, "recovery-test", true)
        setContentView(SurfaceView(this).apply { holder.addCallback(this@RecoveryActivity) })
    }
    override fun surfaceCreated(holder: SurfaceHolder) = Unit
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        NativePreview.surface(session, 1L, holder.surface, width, height)
        NativePreview.running(session, true)
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        NativePreview.surface(session, 1L, null, 0, 0)
    }
    override fun onDestroy() {
        NativePreview.destroy(session)
        super.onDestroy()
    }
}
