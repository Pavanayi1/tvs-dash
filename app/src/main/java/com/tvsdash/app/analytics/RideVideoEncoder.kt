package com.tvsdash.app.analytics

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import java.io.File

/**
 * Encodes rendered ride frames into a vertical H.264 MP4 (PROTOTYPE).
 *
 * Frames arrive one by one from the 3D page, each only after the map has
 * finished loading for that camera position, so a render runs far slower than
 * real time. That's why timestamps come from the frame number, not the clock:
 * the film plays at [fps] however long it took to make.
 *
 * Each frame is centre-cropped to 9:16 and stamped with the ride HUD (speed,
 * distance, clock) and the map credits OpenStreetMap's licence asks for.
 */
class RideVideoEncoder(
    private val outFile: File,
    private val fps: Int,
    val width: Int = 1080,
    val height: Int = 1920,
    bitRate: Int = 14_000_000,
) {
    data class Hud(val speedKmh: Int, val distKm: Double, val totalKm: Double, val clock: String)

    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val surface: android.view.Surface
    private val muxer = MediaMuxer(outFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    private var framesOut = 0L
    var framesIn = 0
        private set

    init {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // Output order must equal input order: timestamps are assigned by count.
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = codec.createInputSurface()
        codec.start()
    }

    private val bigText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 92f; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC)
        setShadowLayer(10f, 0f, 2f, 0xAA000000.toInt())
    }
    private val unitText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF6A00.toInt(); textSize = 34f; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setShadowLayer(8f, 0f, 2f, 0xAA000000.toInt())
    }
    private val smallText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xDDFFFFFF.toInt(); textSize = 36f; typeface = Typeface.MONOSPACE
        setShadowLayer(8f, 0f, 2f, 0xAA000000.toInt())
    }
    private val creditText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99FFFFFF.toInt(); textSize = 22f
    }
    private val bar = Paint().apply { color = 0x33FFFFFF }
    private val barFill = Paint().apply { color = 0xFFFF6A00.toInt() }

    fun addFrame(frame: Bitmap, hud: Hud?, title: String) {
        val c: Canvas = if (Build.VERSION.SDK_INT >= 23) surface.lockHardwareCanvas() else surface.lockCanvas(null)
        try {
            c.drawColor(Color.BLACK)
            // Centre-crop the map frame to the video's aspect.
            val srcAspect = frame.width.toFloat() / frame.height
            val dstAspect = width.toFloat() / height
            val src = if (srcAspect > dstAspect) {
                val w = (frame.height * dstAspect).toInt()
                Rect((frame.width - w) / 2, 0, (frame.width + w) / 2, frame.height)
            } else {
                val h = (frame.width / dstAspect).toInt()
                Rect(0, (frame.height - h) / 2, frame.width, (frame.height + h) / 2)
            }
            c.drawBitmap(frame, src, RectF(0f, 0f, width.toFloat(), height.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
            if (hud != null) drawHud(c, hud, title)
        } finally {
            surface.unlockCanvasAndPost(c)
        }
        framesIn++
        drain(endOfStream = false)
    }

    private fun drawHud(c: Canvas, hud: Hud, title: String) {
        val left = 64f
        val base = height - 230f
        c.drawText(hud.speedKmh.toString(), left, base, bigText)
        val w = bigText.measureText(hud.speedKmh.toString())
        c.drawText("KM/H", left + w + 16f, base, unitText)
        c.drawText("%.1f / %.1f km   %s".format(java.util.Locale.US, hud.distKm, hud.totalKm, hud.clock), left, base + 62f, smallText)
        // Progress bar across the bottom.
        val y = height - 120f
        c.drawRect(left, y, width - left, y + 8f, bar)
        val f = if (hud.totalKm > 0) (hud.distKm / hud.totalKm).coerceIn(0.0, 1.0).toFloat() else 0f
        c.drawRect(left, y, left + (width - 2 * left) * f, y + 8f, barFill)
        if (title.isNotBlank()) c.drawText(title, left, 150f, smallText)
        c.drawText("Navigator TVS  ·  © OpenStreetMap contributors · OpenMapTiles · OpenFreeMap · AWS Terrain Tiles",
            left, height - 64f, creditText)
    }

    /** Flushes the encoder and closes the file. Returns false if nothing was written. */
    fun finish(): Boolean {
        return try {
            codec.signalEndOfInputStream()
            drain(endOfStream = true)
            framesOut > 0
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { surface.release() }
            runCatching { if (track >= 0) muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    /** Abandons the render and deletes the partial file. */
    fun abort() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { surface.release() }
        runCatching { if (track >= 0) muxer.stop() }
        runCatching { muxer.release() }
        outFile.delete()
    }

    private fun drain(endOfStream: Boolean) {
        val timeoutUs = if (endOfStream) 20_000L else 0L
        var idleSpins = 0
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, timeoutUs)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                    if (++idleSpins > 250) return // ~5 s with nothing: give up waiting for EOS
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                }
                idx >= 0 -> {
                    idleSpins = 0
                    val buf = codec.getOutputBuffer(idx)
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (buf != null && info.size > 0 && !isConfig && track >= 0) {
                        info.presentationTimeUs = framesOut * 1_000_000L / fps
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        muxer.writeSampleData(track, buf, info)
                        framesOut++
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }
}
