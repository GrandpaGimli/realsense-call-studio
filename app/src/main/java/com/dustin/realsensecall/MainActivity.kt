package com.dustin.realsensecall

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.intel.realsense.librealsense.Colorizer
import com.intel.realsense.librealsense.Config
import com.intel.realsense.librealsense.DeviceListener
import com.intel.realsense.librealsense.GLRsSurfaceView
import com.intel.realsense.librealsense.Option
import com.intel.realsense.librealsense.Pipeline
import com.intel.realsense.librealsense.PipelineProfile
import com.intel.realsense.librealsense.RsContext
import com.intel.realsense.librealsense.StreamFormat
import com.intel.realsense.librealsense.StreamType
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private companion object {
        const val TAG = "RealSenseCallStudio"
        const val REQ_CAMERA = 100
        const val CRASH_LOG = "last_crash.txt"
    }

    private enum class LensMode(val label: String) {
        RGB("RGB Color"),
        DEPTH("Depth 3D"),
        IR_LEFT("IR Left"),
        IR_RIGHT("IR Right"),
        DUAL_IR("Stereo IR"),
        QUAD("All Lenses")
    }

    private enum class ResPreset(val label: String, val w: Int, val h: Int, val fps: Int) {
        AUTO("Auto", 0, 0, 0),
        STANDARD("640x480", 640, 480, 30),
        HD("1280x720", 1280, 720, 30)
    }

    private lateinit var glSurfaceView: GLRsSurfaceView
    private lateinit var statusText: TextView
    private lateinit var hudLabel: TextView
    private lateinit var controlsContainer: LinearLayout
    private lateinit var btnRes: Button
    private lateinit var btnEmitter: Button
    private lateinit var btnRecord: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private var rsContext: RsContext? = null
    private var pipeline: Pipeline? = null
    private var colorizer: Colorizer? = null

    @Volatile
    private var isStreaming = false
    @Volatile
    private var pendingEmitterUpdate: Boolean? = null
    private var streamingThread: Thread? = null
    private var controlsVisible = true

    private var currentLens = LensMode.RGB
    private var currentRes = ResPreset.AUTO
    private var emitterEnabled = true
    private var colorSchemeIndex = 0f
    private var isRecording = false
    private var currentBagPath: String? = null

    private val deviceListener = object : DeviceListener {
        override fun onDeviceAttach() {
            mainHandler.postDelayed({
                if (!isFinishing && !isDestroyed) startStream()
            }, 400L)
        }

        override fun onDeviceDetach() {
            isRecording = false
            mainHandler.post {
                btnRecord.text = "Rec .bag"
                updateHud()
            }
            stopStream()
            showStatus("RealSense disconnected — plug in D435i")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashHandler()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        glSurfaceView = findViewById(R.id.rsSurfaceView)
        statusText = findViewById(R.id.statusText)
        hudLabel = findViewById(R.id.hudLabel)
        controlsContainer = findViewById(R.id.controlsContainer)
        btnRes = findViewById(R.id.btnRes)
        btnEmitter = findViewById(R.id.btnEmitter)
        btnRecord = findViewById(R.id.btnRecord)

        glSurfaceView.setOnClickListener { toggleCleanCallView() }
        bindControls()
        showPreviousCrashIfAny()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        } else {
            initRealSense()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (rsContext != null && !isStreaming) {
            mainHandler.postDelayed({ startStream() }, 300L)
        }
    }

    private fun installCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                File(filesDir, CRASH_LOG).writeText("Thread: ${thread.name}\n\n$sw")
            } catch (_: Exception) {
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun showPreviousCrashIfAny() {
        val f = File(filesDir, CRASH_LOG)
        if (f.exists()) {
            val text = f.readText()
            f.delete()
            AlertDialog.Builder(this)
                .setTitle("Previous Crash Log")
                .setMessage(text.take(3500))
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun bindControls() {
        findViewById<Button>(R.id.btnRgb).setOnClickListener { switchLens(LensMode.RGB) }
        findViewById<Button>(R.id.btnDepth).setOnClickListener { switchLens(LensMode.DEPTH) }
        findViewById<Button>(R.id.btnIrLeft).setOnClickListener { switchLens(LensMode.IR_LEFT) }
        findViewById<Button>(R.id.btnIrRight).setOnClickListener { switchLens(LensMode.IR_RIGHT) }
        findViewById<Button>(R.id.btnDualIr).setOnClickListener { switchLens(LensMode.DUAL_IR) }
        findViewById<Button>(R.id.btnQuad).setOnClickListener { switchLens(LensMode.QUAD) }

        btnEmitter.setOnClickListener {
            emitterEnabled = !emitterEnabled
            btnEmitter.text = if (emitterEnabled) "Emitter: ON" else "Emitter: OFF"
            pendingEmitterUpdate = emitterEnabled
            updateHud()
        }

        findViewById<Button>(R.id.btnPalette).setOnClickListener {
            colorSchemeIndex = (colorSchemeIndex + 1f) % 9f
            val c = colorizer
            if (c != null) {
                try {
                    if (c.supports(Option.COLOR_SCHEME)) {
                        c.setValue(Option.COLOR_SCHEME, colorSchemeIndex)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Palette change failed: ${e.message}")
                }
            }
            updateHud()
        }

        btnRes.setOnClickListener {
            val presets = ResPreset.values()
            currentRes = presets[(currentRes.ordinal + 1) % presets.size]
            btnRes.text = "Res: ${currentRes.label}"
            updateHud()
            restartStream()
        }

        btnRecord.setOnClickListener { toggleRecording() }
        updateHud()
    }

    private fun switchLens(mode: LensMode) {
        if (isRecording) {
            isRecording = false
            btnRecord.text = "Rec .bag"
        }
        currentLens = mode
        updateHud()
        restartStream()
    }

    private fun toggleRecording() {
        if (!isRecording) {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val dir = getExternalFilesDir(null) ?: filesDir
            currentBagPath = File(dir, "d435i_${currentLens.name.lowercase()}_$stamp.bag").absolutePath
            isRecording = true
            btnRecord.text = "Stop REC"
        } else {
            isRecording = false
            btnRecord.text = "Rec .bag"
            showStatus("Saved clip to: ${currentBagPath ?: "app storage"}")
            currentBagPath = null
        }
        updateHud()
        restartStream()
    }

    private fun applyEmitterOnProfile(profile: PipelineProfile?, enabled: Boolean) {
        val dev = profile?.device ?: return
        try {
            val sensors = dev.querySensors()
            try {
                for (sensor in sensors) {
                    if (sensor.supports(Option.EMITTER_ENABLED)) {
                        sensor.setValue(Option.EMITTER_ENABLED, if (enabled) 1f else 0f)
                    }
                }
            } finally {
                sensors.forEach { it.close() }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Emitter toggle failed: ${e.message}")
        } finally {
            dev.close()
        }
    }

    private fun updateHud() {
        val recTag = if (isRecording) " | ● REC" else ""
        val emTag = if (emitterEnabled) "ON" else "OFF"
        hudLabel.text = "${currentLens.label} | ${currentRes.label} | Emitter: $emTag | Pal #${colorSchemeIndex.toInt()}$recTag"
    }

    private fun toggleCleanCallView() {
        controlsVisible = !controlsVisible
        controlsContainer.visibility = if (controlsVisible) View.VISIBLE else View.GONE
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (controlsVisible) {
            controller.show(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun initRealSense() {
        if (rsContext != null) return
        try {
            RsContext.init(applicationContext)
            rsContext = RsContext().apply {
                setDevicesChangedCallback(deviceListener)
            }
            colorizer = Colorizer()
            pipeline = Pipeline()

            val count = rsContext?.queryDevices()?.use { it.deviceCount } ?: 0
            if (count > 0) {
                mainHandler.postDelayed({ startStream() }, 400L)
            } else {
                showStatus("Plug in your RealSense D435i via USB 3.0...")
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Init error", e)
            showStatus("Init error: ${e.message}")
        }
    }

    private fun buildConfig(mode: LensMode, res: ResPreset, useAnyColorFormat: Boolean, bagPath: String?): Config {
        val cfg = Config()
        cfg.disableAllStreams()
        val colorFmt = if (useAnyColorFormat) StreamFormat.ANY else StreamFormat.RGB8
        when (mode) {
            LensMode.RGB -> cfg.enableStream(StreamType.COLOR, -1, res.w, res.h, colorFmt, res.fps)
            LensMode.DEPTH -> cfg.enableStream(StreamType.DEPTH, -1, res.w, res.h, StreamFormat.Z16, res.fps)
            LensMode.IR_LEFT -> cfg.enableStream(StreamType.INFRARED, 1, res.w, res.h, StreamFormat.Y8, res.fps)
            LensMode.IR_RIGHT -> cfg.enableStream(StreamType.INFRARED, 2, res.w, res.h, StreamFormat.Y8, res.fps)
            LensMode.DUAL_IR -> {
                cfg.enableStream(StreamType.INFRARED, 1, res.w, res.h, StreamFormat.Y8, res.fps)
                cfg.enableStream(StreamType.INFRARED, 2, res.w, res.h, StreamFormat.Y8, res.fps)
            }
            LensMode.QUAD -> {
                cfg.enableStream(StreamType.COLOR, -1, res.w, res.h, colorFmt, res.fps)
                cfg.enableStream(StreamType.DEPTH, -1, res.w, res.h, StreamFormat.Z16, res.fps)
                cfg.enableStream(StreamType.INFRARED, 1, res.w, res.h, StreamFormat.Y8, res.fps)
                cfg.enableStream(StreamType.INFRARED, 2, res.w, res.h, StreamFormat.Y8, res.fps)
            }
        }
        if (bagPath != null) {
            cfg.enableRecordToFile(bagPath)
        }
        return cfg
    }

    @Synchronized
    private fun startStream() {
        if (isStreaming) return
        val pipe = pipeline ?: return
        isStreaming = true

        streamingThread = Thread {
            var activeProfile: PipelineProfile? = null
            try {
                val bag = if (isRecording) currentBagPath else null
                activeProfile = try {
                    buildConfig(currentLens, currentRes, useAnyColorFormat = false, bagPath = bag).use { cfg ->
                        pipe.start(cfg)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Primary profile failed (${e.message}), retrying Auto...")
                    mainHandler.post {
                        currentRes = ResPreset.AUTO
                        btnRes.text = "Res: Auto"
                        updateHud()
                    }
                    buildConfig(currentLens, ResPreset.AUTO, useAnyColorFormat = true, bagPath = bag).use { fallback ->
                        pipe.start(fallback)
                    }
                }

                applyEmitterOnProfile(activeProfile, emitterEnabled)
                pendingEmitterUpdate = null
                showStatus(null)

                while (isStreaming && !Thread.currentThread().isInterrupted) {
                    pendingEmitterUpdate?.let { desired ->
                        pendingEmitterUpdate = null
                        applyEmitterOnProfile(activeProfile, desired)
                    }
                    pipe.waitForFrames().use { frames ->
                        if (currentLens == LensMode.DEPTH || currentLens == LensMode.QUAD) {
                            colorizer?.process(frames)?.use { processed ->
                                glSurfaceView.upload(processed)
                            }
                        } else {
                            glSurfaceView.upload(frames)
                        }
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Streaming error: ${e.message}", e)
                showStatus("Stream error: ${e.message ?: "check USB 3.0 cable"}")
            } finally {
                isStreaming = false
                try {
                    activeProfile?.close()
                } catch (_: Exception) {
                }
                try {
                    pipe.stop()
                } catch (_: Exception) {
                }
            }
        }.also { it.start() }
    }

    @Synchronized
    private fun stopStream() {
        isStreaming = false
        streamingThread?.interrupt()
        try {
            streamingThread?.join(1500)
        } catch (_: InterruptedException) {
        }
        streamingThread = null
        mainHandler.post {
            try {
                glSurfaceView.clear()
            } catch (_: Exception) {
            }
        }
    }

    private fun restartStream() {
        stopStream()
        val count = try {
            rsContext?.queryDevices()?.use { it.deviceCount } ?: 0
        } catch (_: Exception) {
            0
        }
        if (count > 0) startStream()
    }

    private fun showStatus(message: String?) {
        mainHandler.post {
            if (message == null) {
                statusText.visibility = View.GONE
            } else {
                statusText.text = message
                statusText.visibility = View.VISIBLE
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA &&
            grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            initRealSense()
        } else {
            showStatus("Camera permission required to access RealSense USB device.")
        }
    }

    override fun onResume() {
        super.onResume()
        if (rsContext != null && !isStreaming) restartStream()
    }

    override fun onPause() {
        if (isRecording) {
            isRecording = false
            btnRecord.text = "Rec .bag"
        }
        stopStream()
        super.onPause()
    }

    override fun onDestroy() {
        stopStream()
        try { colorizer?.close() } catch (_: Exception) {}
        try { pipeline?.close() } catch (_: Exception) {}
        try { rsContext?.close() } catch (_: Exception) {}
        try { glSurfaceView.close() } catch (_: Exception) {}
        super.onDestroy()
    }
}
