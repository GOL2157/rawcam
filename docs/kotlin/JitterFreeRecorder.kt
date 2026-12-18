package com.joshua.rawcam

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Camera2 -> MediaCodec (input Surface) -> MediaMuxer, with muxer PTS regenerated from a frame
 * counter: pts_us = round(n * 1_000_000 * fpsDen / fpsNum). Camera timestamps are only used to
 * detect late/dropped frames and to produce the jitter statistics.
 *
 * Requires the CAMERA permission to be granted before [start]. Call [start]/[stop]/[runTest]
 * from any thread; all callbacks run on dedicated HandlerThreads.
 */
class JitterFreeRecorder(
    context: Context,
    private val output: File,
    private val size: Size = Size(1920, 1080),
    /** Frame rate as a rational: 30/1, 60/1, 30000/1001, 24000/1001 ... */
    private val fpsNum: Int = 30,
    private val fpsDen: Int = 1,
    private val dropPolicy: DropPolicy = DropPolicy.SKIP_SLOT,
    /** A frame whose camera delta exceeds this many frame durations marks missing slots. */
    private val lateThreshold: Double = 1.5,
    private val bitrate: Int = 20_000_000,
    /** Manual exposure; null = half the frame duration. Only used when AE can be turned off. */
    private val exposureNs: Long? = null,
    /** Manual ISO; null = 400 clamped to the sensor range. Only used with manual AE-off. */
    private val iso: Int? = null,
    private val cameraId: String? = null,
    private val orientationDegrees: Int = 0,
    private val report: (String) -> Unit = { Log.i(TAG, it) }
) {
    enum class DropPolicy {
        /** Leave a hole in the PTS timeline (players hold the previous frame). */
        SKIP_SLOT,

        /** Re-mux the previous encoded sample into each missing slot. See notes on artifacts. */
        REPEAT_PREVIOUS
    }

    private val appContext = context.applicationContext
    private val cameraManager =
        appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val fps = fpsNum.toDouble() / fpsDen
    private val frameDurUs = 1_000_000.0 * fpsDen / fpsNum
    private val frameDurNs = Math.round(1_000_000_000.0 * fpsDen / fpsNum)

    /** Exact from n every time: no accumulated rounding. Round-half-up in integer math. */
    private fun ptsUs(n: Long): Long =
        (n * 1_000_000L * fpsDen * 2 + fpsNum) / (2L * fpsNum)

    // Threads: camera callbacks and encoder callbacks never share a thread with the UI.
    private var camThread: HandlerThread? = null
    private var encThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private var encHandler: Handler? = null
    private val main = Handler(Looper.getMainLooper())

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var muxerStarted = false
    @Volatile private var running = false

    private val captureFailures = AtomicInteger(0)

    // ---- state touched only on the encoder thread ----
    private var n = 0L                 // next output slot
    private var lastSrcUs = -1L
    private var firstSrcUs = -1L
    private var lastSample: ByteBuffer? = null
    private var lastSampleFlags = 0
    private var dropped = 0
    private var written = 0L
    private var minFps = Double.MAX_VALUE
    private var maxFps = 0.0
    private var maxAbsDriftUs = 0L
    private var lastDriftUs = 0L
    private var frameCount = 0L

    @SuppressLint("MissingPermission")
    fun start() {
        check(!running) { "already running" }
        running = true
        resetStats()

        camThread = HandlerThread("rec-camera").also { it.start() }
        encThread = HandlerThread("rec-encoder").also { it.start() }
        camHandler = Handler(camThread!!.looper)
        encHandler = Handler(encThread!!.looper)

        val id = cameraId ?: pickBackCamera()
        val chars = cameraManager.getCameraCharacteristics(id)
        checkFrameDuration(chars)

        setupEncoder()
        muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            .also { it.setOrientationHint(orientationDegrees) }

        cameraManager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                camera = device
                createSession(device, chars)
            }

            override fun onDisconnected(device: CameraDevice) {
                report("camera disconnected"); device.close(); stop()
            }

            override fun onError(device: CameraDevice, error: Int) {
                report("camera error $error"); device.close(); stop()
            }
        }, camHandler)
    }

    /** Records for [durationMs] (default 60 s) and logs the statistics when finished. */
    fun runTest(durationMs: Long = 60_000L) {
        start()
        main.postDelayed({ stop() }, durationMs)
    }

    fun stop() {
        val h = camHandler ?: return
        if (!running) return
        running = false
        h.post {
            try {
                session?.stopRepeating()
                session?.abortCaptures()
            } catch (_: CameraAccessException) {
            } catch (_: IllegalStateException) {
            }
            session?.close(); session = null
            camera?.close(); camera = null
            try {
                codec?.signalEndOfInputStream() // EOS arrives in the output callback -> finish()
            } catch (e: IllegalStateException) {
                finish()
            }
        }
    }

    // ------------------------------------------------------------------ camera

    private fun pickBackCamera(): String =
        cameraManager.cameraIdList.firstOrNull {
            cameraManager.getCameraCharacteristics(it)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: cameraManager.cameraIdList.first()

    private fun checkFrameDuration(chars: CameraCharacteristics) {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        val minDur = map.getOutputMinFrameDuration(MediaCodec::class.java, size)
        if (minDur > frameDurNs) {
            report("WARNING: $size min frame duration ${minDur}ns > target ${frameDurNs}ns; " +
                    "sensor cannot sustain ${"%.3f".format(fps)} fps at this size")
        }
    }

    /** Prefer min == max == ceil(fps); otherwise nearest fixed range; otherwise best effort. */
    private fun pickFpsRange(chars: CameraCharacteristics): Range<Int>? {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return null
        val target = ceil(fps).toInt()
        ranges.firstOrNull { it.lower == target && it.upper == target }?.let { return it }
        ranges.filter { it.lower == it.upper }.minByOrNull { abs(it.upper - fps) }?.let {
            report("no exact fixed range for $target; using $it"); return it
        }
        report("WARNING: no fixed (min==max) FPS range available; using best effort")
        return ranges.filter { it.upper >= target }.minWithOrNull(
            compareBy<Range<Int>>({ it.upper - target }, { -it.lower })
        ) ?: ranges.maxByOrNull { it.upper }
    }

    @Suppress("DEPRECATION")
    private fun createSession(device: CameraDevice, chars: CameraCharacteristics) {
        // One output surface only: the encoder input.
        device.createCaptureSession(
            listOf(inputSurface!!),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        s.setRepeatingRequest(buildRequest(device, chars), captureCb, camHandler)
                    } catch (e: Exception) {
                        report("setRepeatingRequest failed: $e"); stop()
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    report("session configure failed"); stop()
                }
            }, camHandler
        )
    }

    private fun buildRequest(device: CameraDevice, chars: CameraCharacteristics): CaptureRequest {
        val b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        b.addTarget(inputSurface!!)

        pickFpsRange(chars)?.let {
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
            report("AE target FPS range: $it")
        }

        val manual = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
        if (manual) {
            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            var exp = exposureNs ?: (frameDurNs / 2)
            exp = minOf(exp, frameDurNs * 9 / 10)          // always shorter than the frame
            if (expRange != null) exp = expRange.clamp(exp)
            val sens = (iso ?: 400).let { isoRange?.clamp(it) ?: it }

            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDurNs)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, sens)
            report("manual AE: frameDuration=${frameDurNs}ns exposure=${exp}ns iso=$sens")
        } else {
            report("MANUAL_SENSOR not supported: relying on fixed AE FPS range only")
        }
        return b.build()
    }

    private val captureCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureFailed(
            s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure
        ) {
            captureFailures.incrementAndGet()
        }
    }

    // ----------------------------------------------------------------- encoder

    private fun setupEncoder() {
        val fmt = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height
        ).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setFloat(MediaFormat.KEY_FRAME_RATE, fps.toFloat())
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.setCallback(encoderCb, encHandler)          // must precede configure()
        c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = c.createInputSurface()
        c.start()
        codec = c
    }

    private val encoderCb = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(c: MediaCodec, index: Int) = Unit

        override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
            muxer?.let {
                track = it.addTrack(format)
                it.start()
                muxerStarted = true
            }
        }

        override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                val buf = c.getOutputBuffer(index)
                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (buf != null && !isConfig && info.size > 0 && muxerStarted) {
                    handleSample(buf, info)
                }
            } finally {
                c.releaseOutputBuffer(index, false)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                camHandler?.post { finish() }
            }
        }

        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
            report("codec error: $e")
        }
    }

    /** info.presentationTimeUs here is the camera timestamp (us); we replace it. */
    private fun handleSample(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        val srcUs = info.presentationTimeUs
        var missing = 0

        if (lastSrcUs < 0) {
            firstSrcUs = srcUs
        } else {
            val delta = srcUs - lastSrcUs
            if (delta > lateThreshold * frameDurUs) {
                missing = max(1, (delta / frameDurUs).roundToInt() - 1)
            }
            val inst = 1_000_000.0 / delta
            if (inst < minFps) minFps = inst
            if (inst > maxFps) maxFps = inst
        }
        frameCount++

        if (missing > 0) {
            dropped += missing
            when (dropPolicy) {
                DropPolicy.SKIP_SLOT -> n += missing
                DropPolicy.REPEAT_PREVIOUS -> {
                    val prev = lastSample
                    repeat(missing) {
                        if (prev != null) writeCopy(prev, lastSampleFlags, ptsUs(n))
                        n++ // slot is consumed either way, so timing stays on grid
                    }
                }
            }
        }

        if (dropPolicy == DropPolicy.REPEAT_PREVIOUS) {
            lastSample = copyOf(buf, info)
            lastSampleFlags = info.flags
        }

        val pts = ptsUs(n)
        val drift = (srcUs - firstSrcUs) - pts
        lastDriftUs = drift
        if (abs(drift) > maxAbsDriftUs) maxAbsDriftUs = abs(drift)

        info.presentationTimeUs = pts
        muxer?.writeSampleData(track, buf, info)
        written++
        n++
        lastSrcUs = srcUs
    }

    private fun copyOf(buf: ByteBuffer, info: MediaCodec.BufferInfo): ByteBuffer {
        val dup = buf.duplicate()
        dup.position(info.offset).limit(info.offset + info.size)
        return ByteBuffer.allocate(info.size).put(dup).also { it.flip() }
    }

    private fun writeCopy(data: ByteBuffer, flags: Int, pts: Long) {
        val d = data.duplicate()
        val bi = MediaCodec.BufferInfo()
        bi.set(0, d.remaining(), pts, flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
        muxer?.writeSampleData(track, d, bi)
        written++
    }

    // ------------------------------------------------------------------ finish

    private fun resetStats() {
        n = 0; lastSrcUs = -1; firstSrcUs = -1; lastSample = null; dropped = 0; written = 0
        minFps = Double.MAX_VALUE; maxFps = 0.0; maxAbsDriftUs = 0; lastDriftUs = 0
        frameCount = 0; captureFailures.set(0); track = -1; muxerStarted = false
    }

    /** Runs on the camera thread after EOS. */
    private fun finish() {
        try { if (muxerStarted) muxer?.stop() } catch (e: Exception) { report("muxer stop: $e") }
        try { muxer?.release() } catch (_: Exception) {}
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        inputSurface?.release()
        muxer = null; codec = null; inputSurface = null

        val spanUs = lastSrcUs - firstSrcUs
        val meanFps = if (frameCount > 1 && spanUs > 0)
            (frameCount - 1) * 1_000_000.0 / spanUs else 0.0
        report(
            "=== jitter report (${output.name}) ===\n" +
                    "target fps      : ${"%.4f".format(fps)} ($fpsNum/$fpsDen)\n" +
                    "camera FPS min  : ${"%.2f".format(if (minFps == Double.MAX_VALUE) 0.0 else minFps)}\n" +
                    "camera FPS max  : ${"%.2f".format(maxFps)}\n" +
                    "camera FPS mean : ${"%.4f".format(meanFps)}\n" +
                    "drift (final)   : ${lastDriftUs / 1000.0} ms vs. re-timed output\n" +
                    "drift (max abs) : ${maxAbsDriftUs / 1000.0} ms\n" +
                    "dropped slots   : $dropped (policy=$dropPolicy)\n" +
                    "frames encoded  : $frameCount, samples written: $written\n" +
                    "capture failures: ${captureFailures.get()}\n" +
                    "output duration : ${ptsUs(n) / 1000.0} ms"
        )
        camThread?.quitSafely(); encThread?.quitSafely()
        camThread = null; encThread = null; camHandler = null; encHandler = null
    }

    companion object {
        private const val TAG = "JitterFreeRecorder"
    }
}
