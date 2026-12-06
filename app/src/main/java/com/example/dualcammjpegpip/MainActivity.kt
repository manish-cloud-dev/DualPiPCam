package com.example.dualcammjpegpip

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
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

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var glRecorder: GlCompositeRecorder? = null
    private var mjpegReader: MjpegStreamReader? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    private var activeCameraSurface: Surface? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var isRecording = false
    private var tempRecordFile: File? = null

    // Interactive PiP normalized screen fractions [0..1]
    private var pipLeft = 0.62f
    private var pipTop = 0.14f
    private var pipWidth = 0.34f
    private var pipHeight = 0.24f

    private var isDraggingPip = false
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private lateinit var scaleDetector: ScaleGestureDetector

    private val urlHistory = mutableListOf<String>()
    private lateinit var urlAdapter: ArrayAdapter<String>

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            initTextureListener()
        } else {
            Toast.makeText(this, "Camera & Audio permissions required", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()
        setupUrlHistory()
        setupControls()
        setupPipGestures()
        checkAndRequestPermissions()
    }

    private fun applySystemBarInsets() {
        val initialBottomPad = binding.bottomControls.paddingBottom
        val initialTopPad = binding.topBar.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootLayout) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.setPadding(
                binding.topBar.paddingLeft,
                initialTopPad + bars.top,
                binding.topBar.paddingRight,
                binding.topBar.paddingBottom
            )
            binding.bottomControls.setPadding(
                binding.bottomControls.paddingLeft,
                binding.bottomControls.paddingTop,
                binding.bottomControls.paddingRight,
                initialBottomPad + bars.bottom + 12
            )
            insets
        }
    }

    private fun setupUrlHistory() {
        val prefs = getSharedPreferences("mjpeg_prefs", Context.MODE_PRIVATE)
        val rawJson = prefs.getString("url_history", "[]") ?: "[]"
        runCatching {
            val arr = JSONArray(rawJson)
            for (i in 0 until arr.length()) {
                urlHistory.add(arr.getString(i))
            }
        }
        urlAdapter = ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, urlHistory)
        binding.etStreamUrl.setAdapter(urlAdapter)
        if (urlHistory.isNotEmpty()) {
            binding.etStreamUrl.setText(urlHistory.first(), false)
        }
        binding.etStreamUrl.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && urlHistory.isNotEmpty()) binding.etStreamUrl.showDropDown()
        }
        binding.etStreamUrl.setOnClickListener {
            if (urlHistory.isNotEmpty()) binding.etStreamUrl.showDropDown()
        }
    }

    private fun saveUrlToHistory(url: String) {
        urlHistory.remove(url)
        urlHistory.add(0, url)
        while (urlHistory.size > 5) {
            urlHistory.removeAt(urlHistory.lastIndex)
        }
        val arr = JSONArray()
        urlHistory.forEach { arr.put(it) }
        getSharedPreferences("mjpeg_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("url_history", arr.toString())
            .apply()
        urlAdapter.clear()
        urlAdapter.addAll(urlHistory)
        urlAdapter.notifyDataSetChanged()
    }

    private fun checkAndRequestPermissions() {
        val perms = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            initTextureListener()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun initTextureListener() {
        if (binding.previewTextureView.isAvailable) {
            val st = binding.previewTextureView.surfaceTexture!!
            startCompositorAndCamera(st, binding.previewTextureView.width, binding.previewTextureView.height)
        } else {
            binding.previewTextureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    startCompositorAndCamera(surface, width, height)
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
    }

    private fun startCompositorAndCamera(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        glRecorder?.release()
        val recorder = GlCompositeRecorder(surfaceTexture, width, height).apply {
            setPipNormalizedBounds(pipLeft, pipTop, pipWidth, pipHeight)
        }
        glRecorder = recorder

        recorder.initialize { cameraInputSurface ->
            activeCameraSurface = cameraInputSurface
            runOnUiThread { bindCamera(cameraInputSurface) }
        }
    }

    private fun bindCamera(targetSurface: Surface) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            cameraProvider?.unbindAll()

            val selector = CameraSelector.Builder()
                .requireLensFacing(lensFacing)
                .build()

            val preview = Preview.Builder().build().apply {
                setSurfaceProvider { request ->
                    request.provideSurface(targetSurface, cameraExecutor) {}
                }
            }
            cameraProvider?.bindToLifecycle(this, selector, preview)
            val label = if (lensFacing == CameraSelector.LENS_FACING_BACK) "Back Camera" else "Front Camera"
            updateStatus("$label Ready")
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPipGestures() {
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                val centerX = pipLeft + pipWidth / 2f
                val centerY = pipTop + pipHeight / 2f

                pipWidth = (pipWidth * factor).coerceIn(0.20f, 0.75f)
                pipHeight = (pipHeight * factor).coerceIn(0.14f, 0.55f)
                pipLeft = (centerX - pipWidth / 2f).coerceIn(0f, 1f - pipWidth)
                pipTop = (centerY - pipHeight / 2f).coerceIn(0f, 1f - pipHeight)

                glRecorder?.setPipNormalizedBounds(pipLeft, pipTop, pipWidth, pipHeight)
                return true
            }
        })

        binding.previewTextureView.setOnTouchListener { v, event ->
            scaleDetector.onTouchEvent(event)
            val viewW = v.width.toFloat().coerceAtLeast(1f)
            val viewH = v.height.toFloat().coerceAtLeast(1f)
            val normX = event.x / viewW
            val normY = event.y / viewH

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val insideX = normX in pipLeft..(pipLeft + pipWidth)
                    val insideY = normY in pipTop..(pipTop + pipHeight)
                    if (insideX && insideY) {
                        isDraggingPip = true
                        lastTouchX = normX
                        lastTouchY = normY
                        return@setOnTouchListener true
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isDraggingPip && !scaleDetector.isInProgress) {
                       val dx = normX - lastTouchX
                       val dy = normY - lastTouchY
                       pipLeft = (pipLeft + dx).coerceIn(0f, 1f - pipWidth)
                       pipTop = (pipTop + dy).coerceIn(0f, 1f - pipHeight)
                       lastTouchX = normX
                       lastTouchY = normY
                       glRecorder?.setPipNormalizedBounds(pipLeft, pipTop, pipWidth, pipHeight)
                      return@setOnTouchListener true
                     }
                 }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDraggingPip = false
                }
            }
            isDraggingPip || scaleDetector.isInProgress
        }
    }
    private fun setupControls() {
        binding.btnConnect.setOnClickListener {
            val url = binding.etStreamUrl.text.toString().trim()
            if (url.isEmpty()) {
                Toast.makeText(this, "Enter an MJPEG stream URL", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.etStreamUrl.dismissDropDown()
            saveUrlToHistory(url)
            connectMjpegStream(url)
        }

        binding.btnRecord.setOnClickListener {
            if (!isRecording) {
                startRecordingSession()
            } else {
                stopRecordingSession()
            }
        }

        binding.btnFlip.setOnClickListener {
            val surface = activeCameraSurface ?: return@setOnClickListener
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraSelector.LENS_FACING_FRONT
            } else {
                CameraSelector.LENS_FACING_BACK
            }
            bindCamera(surface)
        }

        binding.btnRestart.setOnClickListener {
            restartSession()
        }

        binding.btnQuit.setOnClickListener {
            quitApplication()
        }
    }

    private fun connectMjpegStream(url: String) {
        mjpegReader?.stop()
        mjpegReader = MjpegStreamReader(
            onFrame = { bitmap ->
                glRecorder?.updatePipBitmap(bitmap)
            },
            onStatus = { status ->
                updateStatus(status)
            }
        ).also { it.start(lifecycleScope, url) }
    }

    private fun startRecordingSession() {
        val recorder = glRecorder ?: return
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val tempFile = File(cacheDir, "PIP_REC_$timestamp.mp4")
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
            if (sourceFile != null && sourceFile.exists()) {
                exportToMediaStore(sourceFile)
            }
            updateStatus("Saved to Movies/")
        }
    }

    private fun exportToMediaStore(sourceFile: File) {
        val displayName = sourceFile.name
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/DualCamPiP")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        if (uri != null) {
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            runOnUiThread {
                Toast.makeText(this, "Saved: Movies/DualCamPiP/$displayName", Toast.LENGTH_SHORT).show()
            }
        }
        sourceFile.delete()
    }

    private fun restartSession() {
        if (isRecording) {
            isRecording = false
            binding.btnRecord.text = getString(R.string.btn_record)
        }
        mjpegReader?.stop()
        mjpegReader = null
        cameraProvider?.unbindAll()
        glRecorder?.release()
        glRecorder = null
        activeCameraSurface = null

        pipLeft = 0.62f
        pipTop = 0.14f
        pipWidth = 0.34f
        pipHeight = 0.24f
        updateStatus("Restarting...")
        initTextureListener()
    }

    private fun quitApplication() {
        releaseAllResources()
        finishAndRemoveTask()
    }

    private fun releaseAllResources() {
        isRecording = false
        mjpegReader?.stop()
        mjpegReader = null
        cameraProvider?.unbindAll()
        glRecorder?.release()
        glRecorder = null
        activeCameraSurface = null
        cameraExecutor.shutdown()
    }

    private fun updateStatus(text: String) {
        runOnUiThread {
            binding.tvStatus.text = text
        }
    }

    override fun onDestroy() {
        releaseAllResources()
        super.onDestroy()
    }
}
