package inc.`fun`.joyride.skydive

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference

/** Captures the Android display via MediaProjection into JPEG frames at a target size. */
internal class ScreenCapturer(
    private val context: Context,
    private val permission: Intent,
    initialSize: Pair<Int, Int>,
    private val onStop: () -> Unit,
) : AutoCloseable {
    private val thread = HandlerThread("RS7ride-ScreenCapture").apply { start() }
    private val handler = Handler(thread.looper)
    private val latestJpeg = AtomicReference<ByteArray?>(null)
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    @Volatile var width: Int = initialSize.first
        private set
    @Volatile var height: Int = initialSize.second
        private set
    @Volatile private var closed = false

    fun start() {
        val manager = context.getSystemService(MediaProjectionManager::class.java)!!
        val media = manager.getMediaProjection(Activity.RESULT_OK, permission)
            ?: throw IllegalStateException("MediaProjection unavailable")
        projection = media
        media.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (!closed) onStop()
            }
        }, handler)
        createSurface(width, height)
    }

    @Synchronized
    fun resize(next: Pair<Int, Int>) {
        if (closed) return
        if (next.first == width && next.second == height) return
        width = next.first
        height = next.second
        display?.release()
        display = null
        reader?.close()
        reader = null
        createSurface(width, height)
    }

    private fun createSurface(w: Int, h: Int) {
        val imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        imageReader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride
                val rowPadding = rowStride - pixelStride * w
                val bitmap = Bitmap.createBitmap(
                    w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888
                )
                bitmap.copyPixelsFromBuffer(plane.buffer)
                val cropped = if (rowPadding == 0) bitmap else Bitmap.createBitmap(bitmap, 0, 0, w, h)
                val out = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.JPEG, 70, out)
                if (cropped !== bitmap) cropped.recycle()
                bitmap.recycle()
                latestJpeg.set(out.toByteArray())
            } catch (_: Exception) {
                // Ignore transient frame errors during rotation or teardown.
            } finally {
                image.close()
            }
        }, handler)
        reader = imageReader
        display = projection?.createVirtualDisplay(
            "RS7ride-Capture",
            w, h, context.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader.surface, null, handler
        )
    }

    fun consumeLatestJpeg(): ByteArray? = latestJpeg.getAndSet(null)

    fun peekLatestJpeg(): ByteArray? = latestJpeg.get()

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        display?.release()
        display = null
        reader?.close()
        reader = null
        projection?.stop()
        projection = null
        thread.quitSafely()
    }
}
