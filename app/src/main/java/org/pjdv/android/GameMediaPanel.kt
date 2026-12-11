package org.pjdv.android

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.util.Log
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay

private const val TAG = "PJDVMedia"

internal enum class MovieState(val label: Int) {
    Empty(R.string.media_select), Loading(R.string.media_loading), Playing(R.string.media_playing),
    Paused(R.string.paused), Ended(R.string.media_complete), Error(R.string.media_error)
}

// Keep only media state across adaptive layout changes. The attached view owns the decoder.
internal class GameMediaSession : ViewModel() {
    var file by mutableStateOf<Uri?>(null)
    var state by mutableStateOf(MovieState.Empty)
    var position by mutableIntStateOf(0)
    var duration by mutableIntStateOf(0)
    var ratio by mutableFloatStateOf(16f / 9f)
    var generation by mutableIntStateOf(0)
    val active get() = state == MovieState.Loading || state == MovieState.Playing

    fun choose(uri: Uri) {
        file = uri
        position = 0
        duration = 0
        ratio = 16f / 9f
        start()
    }

    fun start() {
        if (state == MovieState.Ended || state == MovieState.Error) position = 0
        generation++
        state = MovieState.Loading
    }

    fun pause(view: VideoView?) {
        if (!active) return
        if (state == MovieState.Playing && view != null) {
            position = view.currentPosition.coerceAtLeast(position)
            view.pause()
        }
        generation++
        state = MovieState.Paused
        Log.i(TAG, "event=paused positionMs=$position")
    }
}

private fun mediaTime(ms: Int): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

@Composable
internal fun GameMediaPanel() {
    val session: GameMediaSession = viewModel()
    val select = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) session.choose(uri)
    }
    var attached by remember { mutableStateOf<VideoView?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, session) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) session.pause(attached)
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            session.pause(attached)
        }
    }
    val configuration = LocalConfiguration.current
    val dimensions = configuration.screenWidthDp to configuration.screenHeightDp
    var initialDimensions by remember { mutableStateOf(dimensions) }
    LaunchedEffect(dimensions) {
        if (dimensions != initialDimensions) {
            initialDimensions = dimensions
            session.pause(attached)
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.media_heading), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.media_note), style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = { select.launch(arrayOf("video/mp4")) },
            modifier = Modifier.testTag("pjdv_media_pick")) { Text(stringResource(R.string.media_select)) }

        val file = session.file ?: return@Column
        val generation = session.generation
        if (session.active) key(generation) {
            Box(Modifier.fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
                AndroidView(modifier = Modifier.heightIn(max = 280.dp).aspectRatio(session.ratio)
                    .testTag("pjdv_media_view"), factory = { context ->
                    VideoView(context).apply {
                        attached = this
                        setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                        setAudioFocusRequest(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                        setOnPreparedListener { player ->
                            if (session.generation != generation || !session.active) return@setOnPreparedListener
                            val w = player.videoWidth
                            val h = player.videoHeight
                            session.duration = player.duration.coerceAtLeast(0)
                            if (w > 0 && h > 0) session.ratio = w.toFloat() / h
                            Log.i(TAG, "event=prepared size=${w}x$h durationMs=${session.duration}")
                            if (session.position > 0) seekTo(session.position)
                            start()
                        }
                        setOnInfoListener { _, what, _ ->
                            if (session.generation == generation && session.active &&
                                what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                                session.state = MovieState.Playing
                                Log.i(TAG, "event=first_frame positionMs=$currentPosition")
                            }
                            false
                        }
                        setOnCompletionListener {
                            if (session.generation == generation && session.active) {
                                session.position = session.duration
                                session.state = MovieState.Ended
                                Log.i(TAG, "event=complete positionMs=${session.position}")
                            }
                        }
                        setOnErrorListener { _, what, extra ->
                            if (session.generation == generation && session.active) {
                                session.state = MovieState.Error
                                Log.w(TAG, "event=error what=$what extra=$extra")
                            }
                            true
                        }
                        setVideoURI(file)
                    }
                }, onRelease = { video ->
                    video.setOnPreparedListener(null)
                    video.setOnInfoListener(null)
                    video.setOnErrorListener(null)
                    video.setOnCompletionListener(null)
                    video.stopPlayback()
                    if (attached === video) attached = null
                })
            }
        }

        val state = session.state
        LaunchedEffect(generation, state) {
            if (state != MovieState.Playing) return@LaunchedEffect
            val video = attached ?: return@LaunchedEffect
            var reported = session.position / 5000
            while (true) {
                session.position = video.currentPosition.coerceAtLeast(0)
                val bucket = session.position / 5000
                if (bucket > reported) {
                    reported = bucket
                    Log.i(TAG, "event=progress positionMs=${session.position}")
                }
                delay(250)
            }
        }
        Text("${stringResource(state.label)} · ${mediaTime(session.position)} / ${mediaTime(session.duration)}",
            modifier = Modifier.testTag("pjdv_media_status"))
        val action = when {
            session.active -> R.string.pause
            state == MovieState.Paused -> R.string.resume
            else -> R.string.media_replay
        }
        TextButton(onClick = { if (session.active) session.pause(attached) else session.start() },
            modifier = Modifier.testTag("pjdv_media_toggle")) { Text(stringResource(action)) }
    }
}
