package com.example.dualcammjpegpip

import android.util.Size
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.example.dualcammjpegpip.databinding.ActivityMainBinding
import org.json.JSONArray
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.ceil


class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var glRecorder: GlCompositeRecorder? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    private var activeCameraSurface: Surface? = null
    private var isCameraOn = false
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var isLandscapeMode = true
    private var isRecording = false
    private var tempRecordFile: File? = null

    private val pipSlots = mutableListOf<PipStreamSlot>()
    private var nextSlotId = 1
    private var selectedSlotId = -1

    private var draggingSlot: PipStreamSlot? = null
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private lateinit var scaleDetector: ScaleGestureDetector

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val camGranted = grants[Manifest.permission.CAMERA] == true
        val audGranted = grants[Manifest.permission.RECORD_AUDIO] == true
        if (camGranted && isCameraOn) {
            glRecorder?.cameraEnabled = true
            activeCameraSurface?.let { bindCamera(it) }
        } else if (!camGranted && isCameraOn) {
            isCameraOn = false
            glRecorder?.cameraEnabled = false
            updateCameraButtonUi()
            Toast.makeText(this, "Camera permission required", Toast.LENGTH_SHORT).show()
        }
        if (audGranted && pendingRecordStart) {
            pendingRecordStart = false
            startRecordingSession()
        }
    }

    private var pendingRecordStart = false

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()
        setupControls()
        setupPipGestures()
        initTextureListener()
    }

    private fun applySystemBarInsets() {
        val initTop = binding.topBar.paddingTop
        val initBottom = binding.bottomRibbon.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootLayout) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.setPadding(
                binding.topBar.paddingLeft, initTop + bars.top,
                binding.topBar.paddingRight, binding.topBar.paddingBottom
            )
            binding.bottomRibbon.setPadding(
                binding.bottomRibbon.paddingLeft, binding.bottomRibbon.paddingTop,
                binding.bottomRibbon.paddingRight, initBottom + bars.bottom + 8
            )
            insets
        }
    }

    private fun getMaxReadableStreams(): Int {
        val dm = resources.displayMetrics
        val minDp = minOf(dm.widthPixels, dm.heightPixels) / dm.density
        return if (isCameraOn) {
            if (minDp >= 600f) 3 else 2
        } else {
            if (minDp >= 600f) 6 else 4
        }
    }
    private fun showAddStreamDialog() {
        val maxAllowed = getMaxReadableStreams()
        if (pipSlots.size >= maxAllowed) {
            Toast.makeText(
                this,
                "Max $maxAllowed readable streams for current screen/mode",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val history = loadUrlHistory()
        val input = AutoCompleteTextView(this).apply {
            hint = getString(R.string.url_hint)
            setSingleLine(true)
            setPadding(40, 32, 40, 32)
            threshold = 0
            setAdapter(ArrayAdapter(this@MainActivity, android.R.layout.simple_dropdown_item_1line, history))
            if (history.isNotEmpty()) setText(history.first(), false)
            setOnClickListener { if (history.isNotEmpty()) showDropDown() }
            setOnFocusChangeListener { _, hasFocus -> if (hasFocus && history.isNotEmpty()) showDropDown() }
        }

        AlertDialog.Builder(this)
            .setTitle("Add MJPEG Stream (${pipSlots.size + 1}/$maxAllowed)")
            .setView(input)
            .setPositiveButton("Connect") { _, _ ->
                val url = input.text.toString().trim()
                if (url.isNotEmpty()) {
                    saveUrlToHistory(url)
                    addStreamSlot(url)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addStreamSlot(url: String) {
        val slot = PipStreamSlot(id = nextSlotId++, url = url)
        slot.reader = MjpegStreamReader(
            onFrame = { bmp ->
                slot.pendingBitmap.set(bmp)
                glRecorder?.requestRender()
            },
            onStatus = { status ->
                updateStatus("S${slot.id}: $status")
            }
        ).also { it.start(lifecycleScope, url) }

        pipSlots.add(slot)
        selectedSlotId = slot.id
        glRecorder?.selectedSlotId = selectedSlotId
        recalculateDynamicLayout()
        updateStreamButtonsUi()
    }

    private fun removeSelectedStreamSlot() {
        if (pipSlots.isEmpty()) return
        val target = pipSlots.find { it.id == selectedSlotId } ?: pipSlots.last()
        target.reader?.stop()
        pipSlots.remove(target)
        selectedSlotId = pipSlots.lastOrNull()?.id ?: -1
        glRecorder?.selectedSlotId = selectedSlotId
        recalculateDynamicLayout()
        updateStreamButtonsUi()
    }

    private fun recalculateDynamicLayout() {
        val count = pipSlots.size
        if (count == 0) {
            glRecorder?.syncSlots(emptyList())
            return
        }

        val topMargin = 0.14f
        val bottomMargin = 0.16f
        val usableH = (1f - topMargin - bottomMargin).coerceAtLeast(0.4f)
        val gap = 0.015f

        if (!isCameraOn) {
            // Adaptive Grid Mode (1x1, 1x2, 2x2, 2x3 / 3x2)
            val cols: Int
            val rows: Int
            if (isLandscapeMode) {
                when (count) {
                    1 -> { cols = 1; rows = 1 }
                    2 -> { cols = 2; rows = 1 }
                    3, 4 -> { cols = 2; rows = 2 }
                    else -> { cols = 3; rows = 2 }
                }
            } else {
                when (count) {
                    1 -> { cols = 1; rows = 1 }
                    2 -> { cols = 1; rows = 2 }
                    3, 4 -> { cols = 2; rows = 2 }
                    else -> { cols = 2; rows = 3 }
                }
            }

            val tileW = (1f - gap * (cols + 1)) / cols
            val tileH = (usableH - gap * (rows + 1)) / rows

            pipSlots.forEachIndexed { idx, slot ->
                val r = idx / cols
                val c = idx % cols
                slot.left = gap + c * (tileW + gap)
                slot.top = topMargin + gap + r * (tileH + gap)
                slot.width = tileW
                slot.height = tileH
                slot.isSquare = false
            }
        } else {
            // Floating PiP Overlay Mode over Full-Screen Camera
            val pipW = if (isLandscapeMode) 0.28f else 0.36f
            val pipH = if (isLandscapeMode) 0.26f else 0.22f
            pipSlots.forEachIndexed { idx, slot ->
                slot.width = pipW
                slot.height = if (slot.isSquare) pipW * (9f / 16f) else pipH
                slot.left = (1f - pipW - 0.03f).coerceAtLeast(0.02f)
                slot.top = (topMargin + 0.02f + idx * (slot.height + 0.02f))
                    .coerceAtMost(1f - bottomMargin - slot.height)
            }
        }
        glRecorder?.syncSlots(pipSlots)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPipGestures() {
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (!isCameraOn) return false
                val slot = pipSlots.find { it.id == selectedSlotId } ?: return false
                val f = detector.scaleFactor
                val cx = slot.left + slot.width / 2f
                val cy = slot.top + slot.height / 2f

                slot.width = (slot.width * f).coerceIn(0.18f, 0.75f)
                slot.height = (slot.height * f).coerceIn(0.14f, 0.65f)
                slot.left = (cx - slot.width / 2f).coerceIn(0f, 1f - slot.width)
                slot.top = (cy - slot.height / 2f).coerceIn(0f, 1f - slot.height)
                glRecorder?.requestRender()
                return true
            }
        })

        binding.previewTextureView.setOnTouchListener { v, event ->
            scaleDetector.onTouchEvent(event)
            val normX = event.x / v.width.toFloat().coerceAtLeast(1f)
            val normY = event.y / v.height.toFloat().coerceAtLeast(1f)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val hit = pipSlots.lastOrNull { s ->
                        normX in s.left..(s.left + s.width) && normY in s.top..(s.top + s.height)
                    }
                    if (hit != null) {
                        selectedSlotId = hit.id
                        glRecorder?.selectedSlotId = hit.id
                        draggingSlot = if (isCameraOn) hit else null
                        lastTouchX = normX
                        lastTouchY = normY
                        glRecorder?.requestRender()
                        return@setOnTouchListener true
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    val slot = draggingSlot
                    if (isCameraOn && slot != null && !scaleDetector.isInProgress) {
                        slot.left = (slot.left + (normX - lastTouchX)).coerceIn(0f, 1f - slot.width)
                        slot.top = (slot.top + (normY - lastTouchY)).coerceIn(0f, 1f - slot.height)
                        lastTouchX = normX
                        lastTouchY = normY
                        glRecorder?.requestRender()
                        return@setOnTouchListener true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> draggingSlot = null
            }
            draggingSlot != null || scaleDetector.isInProgress
        }
    }

    private fun setupControls() {
        binding.btnCamToggle.setOnClickListener {
            toggleDeviceCamera()
        }

        binding.btnFlip.setOnClickListener {
            if (!isCameraOn) return@setOnClickListener
            val surface = activeCameraSurface ?: return@setOnClickListener
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraSelector.LENS_FACING_FRONT
            } else {
                CameraSelector.LENS_FACING_BACK
            }
            bindCamera(surface)
        }

        binding.btnAddStream.setOnClickListener {
            showAddStreamDialog()
        }

        binding.btnRemoveStream.setOnClickListener {
            removeSelectedStreamSlot()
        }

        binding.btnRecord.setOnClickListener {
            if (!isRecording) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    pendingRecordStart = true
                    permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                } else {
                    startRecordingSession()
                }
            } else {
                stopRecordingSession()
            }
        }

        binding.btnOrientation.setOnClickListener {
            toggleOrientationMode()
        }

        binding.btnShape.setOnClickListener {
            toggleSelectedPipShape()
        }

        binding.btnRestart.setOnClickListener {
            restartSession()
        }

        binding.btnQuit.setOnClickListener {
            quitApplication()
        }
    }

    private fun toggleDeviceCamera() {
        if (!isCameraOn) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED
            ) {
                isCameraOn = true
                updateCameraButtonUi()
                permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
                return
            }
            isCameraOn = true
            glRecorder?.cameraEnabled = true
            activeCameraSurface?.let { bindCamera(it) }
            // Trim excess tiles if switching from grid to floating PiP cap
            val maxPip = getMaxReadableStreams()
            while (pipSlots.size > maxPip) {
                pipSlots.removeAt(pipSlots.lastIndex).reader?.stop()
            }
        } else {
            isCameraOn = false
            glRecorder?.cameraEnabled = false
            cameraProvider?.unbindAll()
            updateStatus("Cam OFF")
        }
        updateCameraButtonUi()
        updateStreamButtonsUi()
        recalculateDynamicLayout()
        glRecorder?.requestRender()
    }

    private fun toggleOrientationMode() {
        isLandscapeMode = !isLandscapeMode
        glRecorder?.isLandscape = isLandscapeMode
        requestedOrientation = if (isLandscapeMode) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        binding.btnOrientation.text = getString(
            if (isLandscapeMode) R.string.btn_orient_land else R.string.btn_orient_port
        )
        recalculateDynamicLayout()
    }

    private fun toggleSelectedPipShape() {
        if (!isCameraOn) {
            Toast.makeText(this, "Shape toggle applies when Cam is ON", Toast.LENGTH_SHORT).show()
            return
        }
        val slot = pipSlots.find { it.id == selectedSlotId } ?: return
        slot.isSquare = !slot.isSquare
        val viewAspect = binding.previewTextureView.width.toFloat().coerceAtLeast(1f) /
            binding.previewTextureView.height.toFloat().coerceAtLeast(1f)
        slot.height = if (slot.isSquare) {
            (slot.width * viewAspect).coerceIn(0.16f, 0.65f)
        } else {
            (slot.width * viewAspect * 0.65f).coerceIn(0.14f, 0.55f)
        }
        glRecorder?.requestRender()
    }

    private fun initTextureListener() {
        if (binding.previewTextureView.isAvailable) {
            val st = binding.previewTextureView.surfaceTexture!!
            startCompositor(st, binding.previewTextureView.width, binding.previewTextureView.height)
        } else {
            binding.previewTextureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    startCompositor(surface, width, height)
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                    glRecorder?.updatePreviewSize(width, height)
                }
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
    }

    private fun startCompositor(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        glRecorder?.release()
        val recorder = GlCompositeRecorder(surfaceTexture, width, height).apply {
            cameraEnabled = isCameraOn
            isLandscape = isLandscapeMode
            selectedSlotId = this@MainActivity.selectedSlotId
        }
        glRecorder = recorder
        recorder.initialize { surface ->
            activeCameraSurface = surface
            if (isCameraOn) {
                runOnUiThread { bindCamera(surface) }
            }
            recalculateDynamicLayout()
        }
    }

        private fun bindCamera(targetSurface: Surface) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            cameraProvider?.unbindAll()

            val rotation = binding.previewTextureView.display?.rotation ?: Surface.ROTATION_0
            val resSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1920, 1080),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()

            val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
            val preview = Preview.Builder()
                .setResolutionSelector(resSelector)
                .setTargetRotation(rotation)
                .build().apply {
                    setSurfaceProvider { req ->
                        glRecorder?.cameraSurfaceTexture?.setDefaultBufferSize(
                            req.resolution.width,
                            req.resolution.height
                        )
                        req.provideSurface(targetSurface, cameraExecutor) {}
                    }
                }
            cameraProvider?.bindToLifecycle(this, selector, preview)
            val label = if (lensFacing == CameraSelector.LENS_FACING_BACK) "Back Cam" else "Front Cam"
            updateStatus("$label ON (${if (isLandscapeMode) "Land" else "Port"})")
        }, ContextCompat.getMainExecutor(this))
    }


    private fun startRecordingSession() {
        val recorder = glRecorder ?: return
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val tempFile = File(cacheDir, "PIP_REC_$ts.mp4")
        tempRecordFile = tempFile
        recorder.startRecording(tempFile)
        isRecording = true
        binding.btnRecord.text = getString(R.string.btn_stop)
        updateStatus("Recording...")
    }

    private fun stopRecordingSession() {
        val recorder = glRecorder ?: return
        val sourceFile = tempRecordFile
        isRecording = false
        binding.btnRecord.text = getString(R.string.btn_record)
        updateStatus("Saving MP4...")
        recorder.stopRecording {
            if (sourceFile != null && sourceFile.exists()) exportToMediaStore(sourceFile)
            updateStatus("Saved to Movies/")
        }
    }

    private fun exportToMediaStore(sourceFile: File) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, sourceFile.name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/DualCamPiP")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        if (uri != null) {
            contentResolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { it.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            runOnUiThread { Toast.makeText(this, "Saved: Movies/DualCamPiP/${sourceFile.name}", Toast.LENGTH_SHORT).show() }
        }
        sourceFile.delete()
    }

    private fun restartSession() {
        if (isRecording) {
            isRecording = false
            binding.btnRecord.text = getString(R.string.btn_record)
        }
        pipSlots.forEach { it.reader?.stop() }
        pipSlots.clear()
        selectedSlotId = -1
        isCameraOn = false
        cameraProvider?.unbindAll()
        updateCameraButtonUi()
        updateStreamButtonsUi()
        glRecorder?.cameraEnabled = false
        glRecorder?.syncSlots(emptyList())
        updateStatus("Reset (Cam OFF)")
    }

    private fun quitApplication() {
        pipSlots.forEach { it.reader?.stop() }
        pipSlots.clear()
        cameraProvider?.unbindAll()
        glRecorder?.release()
        cameraExecutor.shutdown()
        finishAndRemoveTask()
    }

    private fun updateCameraButtonUi() {
        binding.btnCamToggle.text = getString(if (isCameraOn) R.string.btn_cam_on else R.string.btn_cam_off)
        binding.btnFlip.isEnabled = isCameraOn
    }

    private fun updateStreamButtonsUi() {
        binding.btnRemoveStream.visibility = if (pipSlots.isNotEmpty()) View.VISIBLE else View.GONE
        binding.btnAddStream.text = "+ Add (${pipSlots.size}/${getMaxReadableStreams()})"
    }

    private fun loadUrlHistory(): MutableList<String> {
        val raw = getSharedPreferences("mjpeg_prefs", Context.MODE_PRIVATE).getString("url_history", "[]") ?: "[]"
        val list = mutableListOf<String>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) list.add(arr.getString(i))
        }
        return list
    }

    private fun saveUrlToHistory(url: String) {
val list = loadUrlHistory().apply { remove(url); add(0, url) }
while (list.size > 5) list.removeAt(list.lastIndex)
val arr = JSONArray().apply { list.forEach { put(it) } }
getSharedPreferences("mjpeg_prefs", Context.MODE_PRIVATE).edit().putString("url_history", arr.toString()).apply()
}
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        binding.previewTextureView.post {
            glRecorder?.updatePreviewSize(
                binding.previewTextureView.width,
                binding.previewTextureView.height
            )
            if (isCameraOn) {
                activeCameraSurface?.let { bindCamera(it) }
            }
            recalculateDynamicLayout()
        }
    }

private fun updateStatus(text: String) = runOnUiThread { binding.tvStatus.text = text }
override fun onDestroy() {
pipSlots.forEach { it.reader?.stop() }
cameraProvider?.unbindAll()
glRecorder?.release()
cameraExecutor.shutdown()
super.onDestroy()
}
}
