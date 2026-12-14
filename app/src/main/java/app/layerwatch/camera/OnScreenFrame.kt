package app.layerwatch.camera

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

private const val TAG = "layerwatch.snapshot"

/**
 * Copies the video frame [view] is showing, at the stream's own size, off its surface: no
 * second stream from the printer, whose camera serves a second client badly. Null when there's
 * no frame to copy (no video yet, the surface gone) or the copy fails.
 */
@OptIn(UnstableApi::class)
@MainThread
suspend fun copyShownFrame(view: PlayerView, player: Player): Bitmap? {
    val surface = view.videoSurfaceView as? SurfaceView ?: return null
    val size = player.videoSize
    if (size.width <= 0 || size.height <= 0 || !surface.holder.surface.isValid) return null
    val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
    return suspendCancellableCoroutine { cont ->
        PixelCopy.request(surface, bitmap, { result ->
            if (result != PixelCopy.SUCCESS) Log.w(TAG, "copying the frame on screen failed: PixelCopy result $result")
            cont.resume(bitmap.takeIf { result == PixelCopy.SUCCESS })
        }, Handler(Looper.getMainLooper()))
    }
}
