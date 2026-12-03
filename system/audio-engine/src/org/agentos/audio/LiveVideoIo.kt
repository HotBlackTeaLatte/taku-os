// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import java.util.concurrent.Executor

/** The audio host changes its foreground-service types as camera or projection capture starts and stops. */
internal interface LiveVideoHost {
    fun videoForeground(camera: Boolean, projection: Boolean)
}

/**
 * Screen or camera frames for one Live Talk lease, hardware encoded for the provider. All capture and
 * codec work runs serially on one video thread; switching sources fully releases the previous one first.
 *
 * Screen capture mirrors the default display into a non-secure virtual display, so SurfaceFlinger
 * leaves `FLAG_SECURE` windows (passwords, payments, DRM) black. The platform-signed system build holds
 * `CAPTURE_VIDEO_OUTPUT` and mirrors without a prompt; any other install falls back to the standard
 * MediaProjection consent. Rotation or display-size changes (e.g. entering a full-screen landscape game)
 * rebuild the encoder and resize the virtual display automatically, and protected black screens are
 * reported explicitly via [Listener.masked].
 */
internal class LiveVideoIo(private val context: Context, private val listener: Listener) {
    interface Listener {
        /** Capture pipeline is active and producing frames for [source]. Video thread. */
        fun started(source: String) {}
        /** One encoded frame (H.264 Annex B with SPS/PPS on key frames, or a raw VP8 frame). Video thread. */
        fun frame(source: String, monotonicUs: Long, keyFrame: Boolean, data: ByteArray)
        /** Privacy masking changed for [source] (e.g. `FLAG_SECURE`, `DISPLAY_PAUSED`). Video thread. */
        fun masked(source: String, masked: Boolean, reason: String) {}
        /** Capture ended without being asked (projection revoked, camera lost, codec error). Video thread. */
        fun stopped(source: String, reason: String)
    }

    internal data class ScreenMetrics(val width: Int, val height: Int, val dpi: Int, val rotation: Int)

    private val thread = HandlerThread("audio-live-video").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val displayManager by lazy { context.getSystemService(DisplayManager::class.java) }
    private val powerManager by lazy { context.getSystemService(PowerManager::class.java) }
    private val keyguardManager by lazy { context.getSystemService(android.app.KeyguardManager::class.java) }
    private var codec: MediaCodec? = null
    private var input: Surface? = null
    private var display: VirtualDisplay? = null
    private var projection: MediaProjection? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var config: ByteArray? = null
    private var mime = MediaFormat.MIMETYPE_VIDEO_AVC
    private var generation = 0L
    /** Foreground types this instance asked for; released even when capture failed before it had a handle. */
    private var declared = false
    private var screenWidth = 0
    private var screenHeight = 0
    private var screenRotation = -1
    private var displayListener: DisplayManager.DisplayListener? = null
    private var resizeTask: Runnable? = null
    private var secureRecheckTask: Runnable? = null
    private var secureMasked = false
    private var smallFrameStreak = 0
    private var blackProbeStreak = 0
    private var lastSecureProbeMs = 0L
    @Volatile var source = "none"
        private set

    /** Starts [source] (`screen` or `camera`) encoded as [codecName] (`h264` or `vp8`), replacing any current source. */
    fun start(source: String, codecName: String) {
        require(source == "screen" || source == "camera")
        handler.post {
            stopNow()
            val current = ++generation
            this.source = source
            try {
                mime = if(codecName == "vp8") MediaFormat.MIMETYPE_VIDEO_VP8 else MediaFormat.MIMETYPE_VIDEO_AVC
                if(source == "screen") startScreen(current) else startCamera(current, bridged = false)
            } catch(error: Exception) {
                fail(current, (error as? AudioFailure)?.code ?: "CAPTURE_FAILED", error)
            }
        }
    }

    fun stop() { handler.post { stopNow() } }

    fun requestKeyframe() {
        handler.post { runCatching { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } }
    }

    /** Stops capture and waits (at most 1 s) until its resources and foreground types are released. */
    fun release() {
        val done = java.util.concurrent.CountDownLatch(1)
        if(!handler.post { try { stopNow() } finally { done.countDown() } }) done.countDown()
        runCatching { done.await(1, java.util.concurrent.TimeUnit.SECONDS) }
        thread.quitSafely()
    }

    private fun fail(current: Long, reason: String, error: Exception? = null) {
        if(current != generation) return
        Log.w("AudioLive", "video source=$source failure=$reason detail=${error?.javaClass?.simpleName ?: ""}")
        val stoppedSource = source
        stopNow()
        listener.stopped(stoppedSource, reason)
    }

    private fun startScreen(current: Long) {
        val metrics = screenMetrics(context)
        val (width, height) = scaled(metrics.width, metrics.height)
        val dpi = metrics.dpi
        screenWidth = width; screenHeight = height; screenRotation = metrics.rotation
        val surface = encoder(current, width, height)
        val vdCallback = object : VirtualDisplay.Callback() {
            override fun onPaused() {
                if(current == generation && source == "screen" && !secureMasked) {
                    secureMasked = true
                    listener.masked("screen", true, "FLAG_SECURE")
                }
            }
            override fun onResumed() {
                if(current == generation && source == "screen" && secureMasked) {
                    secureMasked = false
                    smallFrameStreak = 0
                    blackProbeStreak = 0
                    listener.masked("screen", false, "")
                    requestKeyframe()
                }
            }
        }
        if(context.checkSelfPermission(CAPTURE_VIDEO_OUTPUT) == PackageManager.PERMISSION_GRANTED) {
            // System build: mirror the default display directly, no consent prompt.
            display = displayManager.createVirtualDisplay("taku-live-screen", width, height, dpi, surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, vdCallback, handler)
                ?: throw AudioFailure("CAPTURE_FAILED", "Screen mirroring is unavailable")
            registerDisplayListener(current)
            Log.i("AudioLive", "video screen path=system size=${width}x$height rotation=${metrics.rotation}")
            listener.started("screen")
            return
        }
        // Development install: ask once with the standard MediaProjection consent.
        LiveProjection.request(context) { grant ->
            handler.post {
                if(current != generation) return@post
                if(grant == null) { fail(current, "PERMISSION_DENIED"); return@post }
                try {
                    declare(camera = false, projection = true)
                    val manager = context.getSystemService(MediaProjectionManager::class.java)
                    val granted = manager.getMediaProjection(grant.first, grant.second)
                        ?: throw AudioFailure("PERMISSION_DENIED", "Screen sharing was not allowed")
                    projection = granted
                    granted.registerCallback(object : MediaProjection.Callback() {
                        override fun onStop() { handler.post { fail(current, "PROJECTION_STOPPED") } }
                    }, handler)
                    display = granted.createVirtualDisplay("taku-live-screen", width, height, dpi, 0, surface, vdCallback, handler)
                        ?: throw AudioFailure("CAPTURE_FAILED", "Screen sharing is unavailable")
                    registerDisplayListener(current)
                    Log.i("AudioLive", "video screen path=projection size=${width}x$height rotation=${metrics.rotation}")
                    listener.started("screen")
                } catch(error: Exception) {
                    fail(current, (error as? AudioFailure)?.code ?: "CAPTURE_FAILED", error)
                }
            }
        }
    }

    private fun registerDisplayListener(current: Long) {
        unregisterDisplayListener()
        val watcher = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if(displayId != Display.DEFAULT_DISPLAY || current != generation || source != "screen") return
                resizeTask?.let(handler::removeCallbacks)
                val task = Runnable { rebuildScreenIfChanged(current) }
                resizeTask = task
                handler.postDelayed(task, RESIZE_DEBOUNCE_MS)
            }
        }
        displayListener = watcher
        displayManager.registerDisplayListener(watcher, handler)
    }

    private fun unregisterDisplayListener() {
        resizeTask?.let(handler::removeCallbacks); resizeTask = null
        displayListener?.let { runCatching { displayManager.unregisterDisplayListener(it) } }
        displayListener = null
    }

    /** Rebuilds the encoder and resizes the VirtualDisplay when Display 0 rotates or changes resolution. */
    private fun rebuildScreenIfChanged(current: Long) {
        if(current != generation || source != "screen") return
        val vd = display ?: return
        val metrics = screenMetrics(context)
        val (width, height) = scaled(metrics.width, metrics.height)
        if(width == screenWidth && height == screenHeight && metrics.rotation == screenRotation) return
        val oldCodec = codec
        val oldSurface = input
        try {
            vd.setSurface(null)
            runCatching { oldCodec?.stop() }; runCatching { oldCodec?.release() }
            runCatching { oldSurface?.release() }
            codec = null; input = null; config = null
            screenWidth = width; screenHeight = height; screenRotation = metrics.rotation
            smallFrameStreak = 0; blackProbeStreak = 0
            val newSurface = encoder(current, width, height)
            vd.resize(width, height, metrics.dpi)
            vd.setSurface(newSurface)
            Log.i("AudioLive", "video screen resized size=${width}x$height rotation=${metrics.rotation}")
            if(secureMasked) {
                secureMasked = false
                listener.masked("screen", false, "")
            }
            requestKeyframe()
        } catch(error: Exception) {
            fail(current, (error as? AudioFailure)?.code ?: "CAPTURE_FAILED", error)
        }
    }

    private fun startCamera(current: Long, bridged: Boolean) {
        val hasPerm = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if(!hasPerm) {
            if(bridged) throw AudioFailure("PERMISSION_DENIED", "Allow Taku Audio to use the camera")
            requestCameraBridge(current, needPermission = true)
            return
        }
        try {
            declare(camera = true, projection = false)
        } catch(error: AudioFailure) {
            if(error.code == "PERMISSION_DENIED" && !bridged) {
                requestCameraBridge(current, needPermission = false)
                return
            }
            throw error
        }
        val manager = context.getSystemService(CameraManager::class.java)
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: manager.cameraIdList.firstOrNull() ?: throw AudioFailure("CAPTURE_FAILED", "No camera is available")
        val sizes = manager.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(android.graphics.SurfaceTexture::class.java).orEmpty()
        val size = sizes.filter { maxOf(it.width, it.height) <= MAX_LONG_SIDE }.maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { it.width * it.height } ?: throw AudioFailure("CAPTURE_FAILED", "No camera size is available")
        // The encoder surface must match a size the camera supports exactly.
        val surface = encoder(current, size.width, size.height)
        manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if(current != generation) { device.close(); return }
                camera = device
                val output = OutputConfiguration(surface)
                device.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(output), executor,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(configured: CameraCaptureSession) {
                            if(current != generation) { configured.close(); return }
                            session = configured
                            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply { addTarget(surface) }.build()
                            runCatching { configured.setRepeatingRequest(request, null, handler) }
                                .onSuccess {
                                    Log.i("AudioLive", "video camera=$id size=${size.width}x${size.height}")
                                    listener.started("camera")
                                }
                                .onFailure { fail(current, "CAPTURE_FAILED", it as? Exception) }
                        }
                        override fun onConfigureFailed(failed: CameraCaptureSession) { fail(current, "CAPTURE_FAILED") }
                    }))
            }
            override fun onDisconnected(device: CameraDevice) { device.close(); fail(current, "CAMERA_UNAVAILABLE") }
            override fun onError(device: CameraDevice, error: Int) { device.close(); fail(current, "CAMERA_UNAVAILABLE") }
        })
    }

    private fun requestCameraBridge(current: Long, needPermission: Boolean) {
        LiveCameraBridge.request(context, needPermission) { ok ->
            handler.post {
                if(current != generation) return@post
                if(!ok) { fail(current, "PERMISSION_DENIED"); return@post }
                try { startCamera(current, bridged = true) }
                catch(error: Exception) { fail(current, (error as? AudioFailure)?.code ?: "CAPTURE_FAILED", error) }
            }
        }
    }

    /** A surface-input hardware encoder whose output is delivered on the video thread. */
    private fun encoder(current: Long, width: Int, height: Int): Surface {
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, MAX_FPS.toInt())
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, MAX_FPS)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_US)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_INTERVAL_S)
            if(mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                // Baseline has no B-frames, as the provider requires.
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
            }
        }
        val created = MediaCodec.createEncoderByType(mime)
        codec = created
        config = null
        created.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit
            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if(current != generation) return
                val buffer = runCatching { codec.getOutputBuffer(index) }.getOrNull()
                val bytes = if(buffer != null && info.size > 0) ByteArray(info.size).also {
                    buffer.position(info.offset); buffer.limit(info.offset + info.size); buffer.get(it)
                } else null
                runCatching { codec.releaseOutputBuffer(index, false) }
                if(bytes == null) return
                if(info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) { config = bytes; return }
                val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                val data = if(key && mime == MediaFormat.MIMETYPE_VIDEO_AVC) config?.plus(bytes) ?: bytes else bytes
                if(source == "screen") inspectSecureFrame(current, key, data.size)
                listener.frame(source, info.presentationTimeUs, key, data)
            }
            override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) { fail(current, "CAPTURE_FAILED", error) }
            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit
        }, handler)
        created.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = created.createInputSurface()
        input = surface
        created.start()
        return surface
    }

    /**
     * Detects `FLAG_SECURE` / protected windows whose content SurfaceFlinger blanks to exact `#000000`.
     * Normal screens produce large frames and incur zero probes; only repeated tiny frames trigger a
     * lightweight 48x48 content-region check.
     */
    private fun inspectSecureFrame(current: Long, keyFrame: Boolean, size: Int) {
        if(context.checkSelfPermission(CAPTURE_VIDEO_OUTPUT) != PackageManager.PERMISSION_GRANTED) return
        if(keyguardManager.isKeyguardLocked || !powerManager.isInteractive) return
        val normalThreshold = if(keyFrame) SECURE_NORMAL_KEY_BYTES else SECURE_NORMAL_DELTA_BYTES
        if(size > normalThreshold) {
            smallFrameStreak = 0
            blackProbeStreak = 0
            if(secureMasked) {
                secureRecheckTask?.let(handler::removeCallbacks); secureRecheckTask = null
                secureMasked = false
                listener.masked("screen", false, "")
                requestKeyframe()
            }
            return
        }
        val tinyThreshold = if(keyFrame) SECURE_TINY_KEY_BYTES else SECURE_TINY_DELTA_BYTES
        if(size <= tinyThreshold) smallFrameStreak++
        val now = SystemClock.elapsedRealtime()
        if(smallFrameStreak >= 3 && now - lastSecureProbeMs >= SECURE_PROBE_INTERVAL_MS) {
            probeSecureState(current)
        }
    }

    private fun probeSecureState(current: Long) {
        if(current != generation || source != "screen") return
        if(keyguardManager.isKeyguardLocked || !powerManager.isInteractive) return
        lastSecureProbeMs = SystemClock.elapsedRealtime()
        val black = runCatching { probeContentRegionBlack(context) }.getOrDefault(false)
        if(current != generation || source != "screen") return
        if(black) {
            blackProbeStreak++
            if(blackProbeStreak >= SECURE_PROBE_CONFIRM_COUNT && !secureMasked) {
                secureMasked = true
                Log.i("AudioLive", "video screen masked=true reason=FLAG_SECURE")
                listener.masked("screen", true, "FLAG_SECURE")
            }
            scheduleSecureRecheck(current)
        } else {
            blackProbeStreak = 0
            if(secureMasked) {
                secureRecheckTask?.let(handler::removeCallbacks); secureRecheckTask = null
                secureMasked = false
                smallFrameStreak = 0
                Log.i("AudioLive", "video screen masked=false")
                listener.masked("screen", false, "")
                requestKeyframe()
            }
        }
    }

    private fun scheduleSecureRecheck(current: Long) {
        secureRecheckTask?.let(handler::removeCallbacks)
        val task = Runnable { probeSecureState(current) }
        secureRecheckTask = task
        handler.postDelayed(task, SECURE_PROBE_INTERVAL_MS)
    }

    private fun declare(camera: Boolean, projection: Boolean) {
        declared = true
        (context as? LiveVideoHost)?.videoForeground(camera, projection)
    }

    private fun stopNow() {
        generation++
        unregisterDisplayListener()
        secureRecheckTask?.let(handler::removeCallbacks); secureRecheckTask = null
        secureMasked = false; smallFrameStreak = 0; blackProbeStreak = 0
        screenWidth = 0; screenHeight = 0; screenRotation = -1
        runCatching { session?.close() }; session = null
        runCatching { camera?.close() }; camera = null
        runCatching { display?.release() }; display = null
        runCatching { projection?.stop() }; projection = null
        runCatching { codec?.stop() }; runCatching { codec?.release() }; codec = null
        runCatching { input?.release() }; input = null
        config = null
        source = "none"
        if(declared) { declared = false; runCatching { (context as? LiveVideoHost)?.videoForeground(camera = false, projection = false) } }
    }

    companion object {
        const val CAPTURE_VIDEO_OUTPUT = "android.permission.CAPTURE_VIDEO_OUTPUT"
        const val MAX_LONG_SIDE = 720
        const val MAX_FPS = 2f
        const val REPEAT_US = 3_000_000L
        const val BIT_RATE = 400_000
        const val KEY_INTERVAL_S = 10
        const val SNAPSHOT_LONG_SIDE = 1280
        private const val RESIZE_DEBOUNCE_MS = 150L
        private const val SECURE_PROBE_INTERVAL_MS = 1_500L
        private const val SECURE_PROBE_CONFIRM_COUNT = 2
        private const val SECURE_TINY_DELTA_BYTES = 512
        private const val SECURE_TINY_KEY_BYTES = 2_048
        private const val SECURE_NORMAL_DELTA_BYTES = 1_600
        private const val SECURE_NORMAL_KEY_BYTES = 4_096

        /** Live rotated pixel dimensions of Display 0 (accurate even from a non-visual Service context). */
        fun screenMetrics(context: Context): ScreenMetrics {
            val dm = context.getSystemService(DisplayManager::class.java)
            val disp = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            val dpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(160)
            if(disp != null) {
                val mode = disp.mode
                val rot = disp.rotation
                val landscape = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
                val pw = mode.physicalWidth
                val ph = mode.physicalHeight
                if(pw > 0 && ph > 0) {
                    val w = if(landscape) maxOf(pw, ph) else minOf(pw, ph)
                    val h = if(landscape) minOf(pw, ph) else maxOf(pw, ph)
                    return ScreenMetrics(w, h, dpi, rot)
                }
            }
            val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            return ScreenMetrics(bounds.width().coerceAtLeast(16), bounds.height().coerceAtLeast(16), dpi, Surface.ROTATION_0)
        }

        /**
         * One-shot 48x48 mirror check: returns true only when >=99% of the central content region
         * (excluding status/navigation bars) is exact `#000000`, which is what SurfaceFlinger writes
         * when mirroring a `FLAG_SECURE` / protected window into a non-secure VirtualDisplay.
         */
        private fun probeContentRegionBlack(context: Context): Boolean {
            val w = 48; val h = 48
            val probeThread = HandlerThread("audio-live-secure-probe").apply { start() }
            val reader = android.media.ImageReader.newInstance(w, h, android.graphics.PixelFormat.RGBA_8888, 2)
            val result = java.util.concurrent.atomic.AtomicBoolean(false)
            val done = java.util.concurrent.CountDownLatch(1)
            reader.setOnImageAvailableListener({ source ->
                source.acquireLatestImage()?.use { image ->
                    if(done.count == 0L) return@use
                    val plane = image.planes[0]
                    val buf = plane.buffer
                    val rowStride = plane.rowStride
                    val pixelStride = plane.pixelStride
                    val yStart = h * 12 / 100; val yEnd = h * 88 / 100
                    val xStart = w * 5 / 100; val xEnd = w * 95 / 100
                    var total = 0; var black = 0
                    for(y in yStart until yEnd) {
                        val rowOff = y * rowStride
                        for(x in xStart until xEnd) {
                            val off = rowOff + x * pixelStride
                            val r = buf.get(off).toInt() and 0xff
                            val g = buf.get(off + 1).toInt() and 0xff
                            val b = buf.get(off + 2).toInt() and 0xff
                            total++
                            if(r == 0 && g == 0 && b == 0) black++
                        }
                    }
                    result.set(total > 0 && black * 100 >= total * 99)
                    done.countDown()
                }
            }, Handler(probeThread.looper))
            val vd = context.getSystemService(DisplayManager::class.java).createVirtualDisplay(
                "taku-live-secure-probe", w, h, 160, reader.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR)
            return try {
                if(!done.await(400, java.util.concurrent.TimeUnit.MILLISECONDS)) false else result.get()
            } finally {
                runCatching { vd?.release() }; runCatching { reader.close() }; probeThread.quitSafely()
            }
        }

        /**
         * One coarse 64-bit difference hash of the screen for the proactive dwell check: a single 36x32
         * mirror (status and navigation bars excluded), averaged to a 9x8 luminance grid. Null without
         * the system build's `CAPTURE_VIDEO_OUTPUT` or when no frame arrives within 400 ms. Never kept
         * or sent anywhere; `FLAG_SECURE` windows mirror black like in [snapshot].
         */
        fun screenHash(context: Context): Long? {
            if(context.checkSelfPermission(CAPTURE_VIDEO_OUTPUT) != PackageManager.PERMISSION_GRANTED) return null
            val w = 36; val h = 32
            val thread = HandlerThread("audio-live-dwell-hash").apply { start() }
            val reader = android.media.ImageReader.newInstance(w, h, android.graphics.PixelFormat.RGBA_8888, 2)
            val grid = java.util.concurrent.atomic.AtomicReference<IntArray?>()
            val done = java.util.concurrent.CountDownLatch(1)
            reader.setOnImageAvailableListener({ source ->
                source.acquireLatestImage()?.use { image ->
                    if(done.count == 0L) return@use
                    val plane = image.planes[0]
                    val buf = plane.buffer
                    val top = h * 6 / 100; val bottom = h * 92 / 100
                    val sums = LongArray(72); val counts = IntArray(72)
                    for(y in top until bottom) {
                        val gy = ((y - top) * 8 / (bottom - top)).coerceIn(0, 7)
                        for(x in 0 until w) {
                            val off = y * plane.rowStride + x * plane.pixelStride
                            val luma = ((buf.get(off).toInt() and 0xff) * 299 + (buf.get(off + 1).toInt() and 0xff) * 587 +
                                (buf.get(off + 2).toInt() and 0xff) * 114) / 1000
                            val cell = gy * 9 + (x * 9 / w).coerceIn(0, 8)
                            sums[cell] += luma.toLong(); counts[cell]++
                        }
                    }
                    grid.set(IntArray(72) { if(counts[it] == 0) 0 else (sums[it] / counts[it]).toInt() })
                    done.countDown()
                }
            }, Handler(thread.looper))
            val display = runCatching { context.getSystemService(DisplayManager::class.java).createVirtualDisplay(
                "taku-live-dwell-hash", w, h, 160, reader.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR) }.getOrNull()
            return try {
                if(display == null || !done.await(400, java.util.concurrent.TimeUnit.MILLISECONDS)) null
                else grid.get()?.let(LiveScreenDwellDetector::dHash)
            } finally {
                runCatching { display?.release() }; runCatching { reader.close() }; thread.quitSafely()
            }
        }

        /**
         * One still image of the screen the user is sharing, as a PNG on the read end of a pipe. It
         * mirrors the default display through its own non-secure virtual display, so `FLAG_SECURE`
         * windows stay black. Requires the system build's `CAPTURE_VIDEO_OUTPUT`. Blocks up to 1.5 s.
         */
        fun snapshot(context: Context): android.os.ParcelFileDescriptor {
            if(context.checkSelfPermission(CAPTURE_VIDEO_OUTPUT) != PackageManager.PERMISSION_GRANTED)
                throw AudioFailure("SCREENSHOT_UNAVAILABLE", "Screen snapshots need the Taku OS system build")
            val metrics = screenMetrics(context)
            val (width, height) = scaled(metrics.width, metrics.height, SNAPSHOT_LONG_SIDE)
            val thread = HandlerThread("audio-live-snapshot").apply { start() }
            val reader = android.media.ImageReader.newInstance(width, height, android.graphics.PixelFormat.RGBA_8888, 2)
            val captured = java.util.concurrent.atomic.AtomicReference<android.graphics.Bitmap?>()
            val ready = java.util.concurrent.CountDownLatch(1)
            reader.setOnImageAvailableListener({ source ->
                source.acquireLatestImage()?.use { image ->
                    if(captured.get() != null) return@use
                    val plane = image.planes[0]
                    val padded = plane.rowStride / plane.pixelStride
                    val full = android.graphics.Bitmap.createBitmap(padded, height, android.graphics.Bitmap.Config.ARGB_8888)
                    full.copyPixelsFromBuffer(plane.buffer)
                    captured.set(if(padded == width) full else android.graphics.Bitmap.createBitmap(full, 0, 0, width, height).also { full.recycle() })
                    ready.countDown()
                }
            }, Handler(thread.looper))
            val display = context.getSystemService(DisplayManager::class.java).createVirtualDisplay("taku-live-snapshot", width, height,
                metrics.dpi, reader.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR)
            val bitmap = try {
                if(!ready.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) throw AudioFailure("SCREENSHOT_UNAVAILABLE", "The screen could not be captured")
                captured.get()!!
            } finally {
                runCatching { display?.release() }; runCatching { reader.close() }; thread.quitSafely()
            }
            val (read, write) = android.os.ParcelFileDescriptor.createPipe()
            Thread({
                // A reader that gave up closes its end; that EPIPE must not take the audio host down.
                try { android.os.ParcelFileDescriptor.AutoCloseOutputStream(write).use { output -> bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output) } }
                catch(_: Exception) { runCatching { write.close() } }
                finally { bitmap.recycle() }
            }, "audio-live-snapshot-png").start()
            return read
        }

        /** Scales to at most [longSide] on the long side, keeping the aspect ratio, in multiples of 16. */
        fun scaled(width: Int, height: Int, longSide: Int = MAX_LONG_SIDE): Pair<Int, Int> {
            require(width > 0 && height > 0)
            val factor = minOf(1.0, longSide.toDouble() / maxOf(width, height))
            fun align(value: Int) = maxOf(16, (value * factor).toInt() / 16 * 16)
            return align(width) to align(height)
        }
    }
}

/** Hands one MediaProjection consent result from [LiveProjectionActivity] to the waiting capture. */
internal object LiveProjection {
    private var pending: ((Pair<Int, Intent>?) -> Unit)? = null

    @Synchronized fun request(context: Context, result: (Pair<Int, Intent>?) -> Unit) {
        pending?.invoke(null)
        pending = result
        context.startActivity(Intent(context, LiveProjectionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    @Synchronized fun deliver(code: Int, data: Intent?) {
        val result = pending ?: return
        pending = null
        result(if(code == Activity.RESULT_OK && data != null) code to data else null)
    }
}

/** Transparent host for the system's screen-sharing consent; finishes as soon as the user answers. */
class LiveProjectionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if(savedInstanceState == null)
            startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 1)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        LiveProjection.deliver(resultCode, data)
        finish()
    }

    override fun onDestroy() {
        if(isFinishing) LiveProjection.deliver(RESULT_CANCELED, null)
        super.onDestroy()
    }
}

/**
 * Hands runtime CAMERA permission and TOP-state FGS promotion from [LiveCameraBridgeActivity] back
 * to [LiveVideoIo] when camera capture starts without permission or from another app's foreground.
 */
internal object LiveCameraBridge {
    private var pending: ((Boolean) -> Unit)? = null

    @Synchronized fun request(context: Context, needPermission: Boolean, result: (Boolean) -> Unit) {
        pending?.invoke(false)
        pending = result
        val intent = Intent(context, LiveCameraBridgeActivity::class.java)
            .putExtra("needPermission", needPermission)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        runCatching { context.startActivity(intent) }.onFailure { deliver(false) }
    }

    @Synchronized fun deliver(granted: Boolean) {
        val result = pending ?: return
        pending = null
        result(granted)
    }
}

/**
 * Brief transparent Activity in `org.agentos.audio` that enters TOP state to request `CAMERA`
 * permission if needed and promote [AudioEngineService] with `FOREGROUND_SERVICE_TYPE_CAMERA`.
 */
class LiveCameraBridgeActivity : Activity() {
    private var settled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if(checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            promoteAndFinish(true)
        } else if(savedInstanceState == null) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 2)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        val granted = requestCode == 2 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        promoteAndFinish(granted)
    }

    private fun promoteAndFinish(granted: Boolean) {
        if(settled) return
        settled = true
        if(granted) {
            runCatching {
                startForegroundService(Intent().setComponent(ComponentName(this, AudioEngineService::class.java))
                    .setAction(AudioClient.ACTION_PROMOTE_LIVE).putExtra("camera", true))
            }
            // Keep this Activity in TOP state briefly so onStartCommand runs startForeground with WIU allowed.
            android.os.Handler(mainLooper).postDelayed({
                LiveCameraBridge.deliver(true)
                finish()
                overridePendingTransition(0, 0)
            }, 150)
            return
        }
        LiveCameraBridge.deliver(false)
        finish()
        overridePendingTransition(0, 0)
    }

    override fun onDestroy() {
        if(isFinishing && !settled) { settled = true; LiveCameraBridge.deliver(false) }
        super.onDestroy()
    }
}
