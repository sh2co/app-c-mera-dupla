package com.example.dualcam

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.CamcorderProfile
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Crop
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@androidx.annotation.OptIn(UnstableApi::class)
class MainActivity : ComponentActivity() {

    private lateinit var timer: TextView
    private lateinit var status: TextView
    private lateinit var storage: TextView
    private lateinit var btnRec: Button
    private lateinit var btnPause: Button
    private lateinit var btnTest: Button
    private lateinit var spinner: Spinner
    private lateinit var boxes: LinearLayout
    private lateinit var boxH: FrameLayout
    private lateinit var boxV: FrameLayout
    private lateinit var imgH: ImageView
    private lateinit var imgV: ImageView
    private lateinit var ringH: View
    private lateinit var ringV: View

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var analysis: ImageAnalysis? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var startMs = 0L
    private var pausedTotal = 0L
    private var pausedAt = 0L
    private var qualities: List<Quality> = emptyList()
    private var selectedQuality: Quality = Quality.FHD

    @Volatile private var upW = 0
    @Volatile private var upH = 0
    @Volatile private var rotDeg = 0
    private var lastFrameMs = 0L

    private val handler = Handler(Looper.getMainLooper())
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("dualcam", Context.MODE_PRIVATE) }

    private val ticker = object : Runnable {
        override fun run() {
            if (recording != null) {
                val s = elapsedMs() / 1000
                timer.setTextColor(if (pausedAt != 0L) Color.YELLOW else Color.RED)
                timer.text = String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
            }
            updateInfo()
            handler.postDelayed(this, 500)
        }
    }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
            if (r.values.all { it }) startCamera() else status.text = "Permissões negadas"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        timer = findViewById(R.id.timer)
        status = findViewById(R.id.status)
        storage = findViewById(R.id.storage)
        btnRec = findViewById(R.id.btnRec)
        btnPause = findViewById(R.id.btnPause)
        btnTest = findViewById(R.id.btnTest)
        spinner = findViewById(R.id.spinnerQuality)
        boxes = findViewById(R.id.boxes)
        boxH = findViewById(R.id.boxH)
        boxV = findViewById(R.id.boxV)
        imgH = findViewById(R.id.imgH)
        imgV = findViewById(R.id.imgV)
        ringH = makeRing().also { boxH.addView(it) }
        ringV = makeRing().also { boxV.addView(it) }
        setupTap(imgH, ringH, true)
        setupTap(imgV, ringV, false)

        selectedQuality = when (prefs.getString("q", "FHD")) {
            "UHD" -> Quality.UHD
            "HD" -> Quality.HD
            else -> Quality.FHD
        }

        btnRec.background = rounded("#E53935")
        btnRec.setTextColor(Color.WHITE)
        btnRec.text = "● Gravar"
        btnPause.background = rounded("#555555")
        btnPause.setTextColor(Color.WHITE)
        setPauseEnabled(false)
        btnPause.setOnClickListener { togglePause() }
        btnRec.setOnClickListener { if (recording == null) startRecording() else stopRecording() }
        btnTest.setOnClickListener { testConcurrentCameras() }

        boxes.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                boxes.viewTreeObserver.removeOnGlobalLayoutListener(this)
                layoutBoxes()
            }
        })

        val perms = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (perms.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) {
            startCamera()
        } else {
            permLauncher.launch(perms)
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    override fun onDestroy() {
        super.onDestroy()
        analysisExecutor.shutdown()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @Suppress("DEPRECATION")
    private fun rotation() = windowManager.defaultDisplay.rotation

    private fun makeRing(): View = View(this).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setStroke(dp(2), Color.YELLOW)
            setColor(Color.TRANSPARENT)
        }
        layoutParams = FrameLayout.LayoutParams(dp(64), dp(64))
        alpha = 0f
    }

    private fun layoutBoxes() {
        val cw = boxes.width
        val ch = boxes.height
        if (cw == 0 || ch == 0) return
        val land = cw > ch
        boxes.orientation = if (land) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        val gap = dp(8)
        val hw: Int
        val hh: Int
        val vw: Int
        val vh: Int
        if (!land) {
            var w1 = cw
            var h1 = w1 * 9 / 16
            var h2 = (ch - h1 - gap).coerceAtLeast(dp(80))
            var w2 = h2 * 9 / 16
            if (w2 > cw) { w2 = cw; h2 = w2 * 16 / 9 }
            hw = w1; hh = h1; vw = w2; vh = h2
        } else {
            var h2 = ch
            var w2 = h2 * 9 / 16
            var w1 = (cw - w2 - gap).coerceAtLeast(dp(80))
            var h1 = w1 * 9 / 16
            if (h1 > ch) { h1 = ch; w1 = h1 * 16 / 9 }
            hw = w1; hh = h1; vw = w2; vh = h2
        }
        boxH.layoutParams = LinearLayout.LayoutParams(hw, hh).apply {
            gravity = Gravity.CENTER
            if (land) rightMargin = gap else bottomMargin = gap
        }
        boxV.layoutParams = LinearLayout.LayoutParams(vw, vh).apply { gravity = Gravity.CENTER }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            provider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val p = provider ?: return
        val rot = rotation()
        val recorder = Recorder.Builder()
            .setQualitySelector(
                QualitySelector.from(selectedQuality, FallbackStrategy.lowerQualityOrHigherThan(selectedQuality))
            ).build()
        val vc = VideoCapture.Builder(recorder).setTargetRotation(rot).build()
        val selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(Size(960, 540), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
            ).build()
        val an = ImageAnalysis.Builder()
            .setResolutionSelector(selector)
            .setTargetRotation(rot)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()
        an.setAnalyzer(analysisExecutor) { img -> onFrame(img) }
        p.unbindAll()
        try {
            camera = p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, vc, an)
            analysis = an
            status.text = "Pronto. Toque em uma das telas para focar."
        } catch (e: Exception) {
            try {
                camera = p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, vc)
                analysis = null
                status.text = "Prévia indisponível nessa qualidade, mas a gravação funciona."
            } catch (e2: Exception) {
                status.text = "Erro ao abrir a câmera: ${e2.message}"
            }
        }
        videoCapture = vc
        camera?.cameraInfo?.let { populateQualities(it) }
    }

    private fun qualityLabel(q: Quality) = when (q) {
        Quality.UHD -> "4K"
        Quality.FHD -> "Full HD 1080p"
        else -> "HD 720p"
    }

    private fun populateQualities(info: CameraInfo) {
        if (qualities.isNotEmpty()) return
        val sup = QualitySelector.getSupportedQualities(info)
        qualities = listOf(Quality.UHD, Quality.FHD, Quality.HD).filter { it in sup }
        if (qualities.isEmpty()) return
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, qualities.map { qualityLabel(it) })
        if (selectedQuality !in qualities) {
            selectedQuality = if (Quality.FHD in qualities) Quality.FHD else qualities.first()
            bindCamera()
        }
        spinner.setSelection(qualities.indexOf(selectedQuality), false)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val q = qualities[pos]
                if (q != selectedQuality && recording == null) {
                    selectedQuality = q
                    val name = when (q) { Quality.UHD -> "UHD"; Quality.HD -> "HD"; else -> "FHD" }
                    prefs.edit().putString("q", name).apply()
                    bindCamera()
                }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    private fun cropRect(w: Int, h: Int, rw: Int, rh: Int): RectF {
        val target = rw.toFloat() / rh
        val cur = w.toFloat() / h
        return if (cur > target) {
            val f = target / cur
            RectF((1 - f) / 2, 0f, (1 + f) / 2, 1f)
        } else {
            val f = cur / target
            RectF(0f, (1 - f) / 2, 1f, (1 + f) / 2)
        }
    }

    private fun cropBitmap(b: Bitmap, rw: Int, rh: Int): Bitmap {
        val r = cropRect(b.width, b.height, rw, rh)
        val x = (r.left * b.width).toInt()
        val y = (r.top * b.height).toInt()
        val w = (r.width() * b.width).toInt().coerceIn(1, b.width - x)
        val h = (r.height() * b.height).toInt().coerceIn(1, b.height - y)
        return Bitmap.createBitmap(b, x, y, w, h)
    }

    private fun onFrame(img: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastFrameMs < 80) { img.close(); return }
        lastFrameMs = now
        try {
            val rot = img.imageInfo.rotationDegrees
            var bmp = img.toBitmap()
            if (rot != 0) {
                bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rot.toFloat()) }, true)
            }
            upW = bmp.width; upH = bmp.height; rotDeg = rot
            val hb = cropBitmap(bmp, 16, 9)
            val vb = cropBitmap(bmp, 9, 16)
            runOnUiThread { imgH.setImageBitmap(hb); imgV.setImageBitmap(vb) }
        } catch (e: Exception) {
        } finally {
            img.close()
        }
    }

    private fun setupTap(img: ImageView, ring: View, isH: Boolean) {
        img.setOnTouchListener { v, ev ->
            if (ev.action == MotionEvent.ACTION_UP && v.width > 0 && v.height > 0) {
                focusAt((ev.x / v.width).coerceIn(0f, 1f), (ev.y / v.height).coerceIn(0f, 1f), isH)
                ring.translationX = ev.x - dp(32)
                ring.translationY = ev.y - dp(32)
                ring.animate().cancel()
                ring.alpha = 1f
                ring.animate().alpha(0f).setStartDelay(900).setDuration(400).start()
            }
            true
        }
    }

    private fun focusAt(u: Float, v: Float, isH: Boolean) {
        val cam = camera ?: return
        val an = analysis ?: return
        if (upW == 0 || upH == 0) return
        try {
            val r = if (isH) cropRect(upW, upH, 16, 9) else cropRect(upW, upH, 9, 16)
            val fu = r.left + u * r.width()
            val fv = r.top + v * r.height()
            val (bx, by) = when (rotDeg) {
                90 -> Pair(fv, 1f - fu)
                180 -> Pair(1f - fu, 1f - fv)
                270 -> Pair(1f - fv, fu)
                else -> Pair(fu, fv)
            }
            val point = SurfaceOrientedMeteringPointFactory(1f, 1f, an).createPoint(bx, by)
            val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                .setAutoCancelDuration(4, TimeUnit.SECONDS).build()
            cam.cameraControl.startFocusAndMetering(action)
        } catch (e: Exception) {
        }
    }

    private fun bytesPerSec(q: Quality): Long {
        val prof: Int
        val fb: Long
        when (q) {
            Quality.UHD -> { prof = CamcorderProfile.QUALITY_2160P; fb = 6_500_000L }
            Quality.FHD -> { prof = CamcorderProfile.QUALITY_1080P; fb = 2_500_000L }
            else -> { prof = CamcorderProfile.QUALITY_720P; fb = 1_500_000L }
        }
        return try {
            if (CamcorderProfile.hasProfile(0, prof)) {
                val p = CamcorderProfile.get(0, prof)
                (p.videoBitRate + p.audioBitRate) / 8L
            } else fb
        } catch (e: Exception) {
            fb
        }
    }

    private fun fmt(sec: Long): String {
        val s = sec.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        return if (h > 0) "$h h $m min" else "$m min"
    }

    private fun updateInfo() {
        val dir = getExternalFilesDir(null) ?: filesDir
        val free = StatFs(dir.path).availableBytes
        val bps = bytesPerSec(selectedQuality).coerceAtLeast(1L)
        val elapsed = if (recording != null) elapsedMs() / 1000 else 0L
        // Considera os 2 arquivos + temporários (~3x o tamanho do vídeo original)
        val remain = (free - 2 * bps * elapsed) / (3 * bps)
        storage.text = String.format(
            Locale.getDefault(), "Livre: %.1f GB • ~%s de gravação (%s)",
            free / 1e9, fmt(remain), qualityLabel(selectedQuality)
        )
    }

    private fun startRecording() {
        val vc = videoCapture ?: return
        val src = File(cacheDir, "src.mp4").also { if (it.exists()) it.delete() }
        val pending = vc.output.prepareRecording(this, FileOutputOptions.Builder(src).build())
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending.withAudioEnabled()
        }
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        spinner.isEnabled = false
        recording = pending.start(ContextCompat.getMainExecutor(this)) { ev ->
            if (ev is VideoRecordEvent.Finalize) {
                recording = null
                if (ev.hasError()) {
                    status.text = "Erro ao gravar (${ev.error})"
                    finishUi()
                } else {
                    processVideo(src)
                }
            }
        }
        startMs = SystemClock.elapsedRealtime()
        pausedTotal = 0L
        pausedAt = 0L
        btnPause.text = "⏸ Pausar"
        setPauseEnabled(true)
        btnRec.text = "■ Parar"
        status.text = "Gravando..."
    }

    private fun rounded(hex: String) = GradientDrawable().apply {
        setColor(Color.parseColor(hex))
        cornerRadius = dp(28).toFloat()
    }

    private fun setPauseEnabled(on: Boolean) {
        btnPause.isEnabled = on
        btnPause.alpha = if (on) 1f else 0.4f
    }

    private fun elapsedMs(): Long {
        val now = SystemClock.elapsedRealtime()
        val cur = if (pausedAt != 0L) now - pausedAt else 0L
        return now - startMs - pausedTotal - cur
    }

    private fun togglePause() {
        val r = recording ?: return
        if (pausedAt != 0L) {
            r.resume()
            pausedTotal += SystemClock.elapsedRealtime() - pausedAt
            pausedAt = 0L
            btnPause.text = "⏸ Pausar"
            status.text = "Gravando..."
        } else {
            r.pause()
            pausedAt = SystemClock.elapsedRealtime()
            btnPause.text = "▶ Continuar"
            status.text = "Gravação pausada"
        }
    }

    private fun finishUi() {
        pausedTotal = 0L
        pausedAt = 0L
        btnPause.text = "⏸ Pausar"
        setPauseEnabled(false)
        timer.setTextColor(Color.WHITE)
        btnRec.text = "● Gravar"
        btnRec.isEnabled = true
        timer.text = "00:00"
        spinner.isEnabled = true
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    private fun stopRecording() {
        recording?.stop()
        btnRec.isEnabled = false
        setPauseEnabled(false)
        status.text = "Finalizando..."
    }

    private fun processVideo(src: File) {
        status.text = "Gerando os dois formatos..."
        val mmr = MediaMetadataRetriever()
        mmr.setDataSource(src.absolutePath)
        var w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toInt() ?: 0
        var h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toInt() ?: 0
        val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0
        mmr.release()
        if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
        val landscape = w >= h

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val cropEffect: Effect = if (landscape) {
            val fx = (h * 9f / 16f) / w
            Crop(-fx, fx, -1f, 1f)
        } else {
            val fy = (w * 9f / 16f) / h
            Crop(-1f, 1f, -fy, fy)
        }
        val origName = if (landscape) "DualCam_${stamp}_horizontal" else "DualCam_${stamp}_vertical"
        val cropName = if (landscape) "DualCam_${stamp}_vertical" else "DualCam_${stamp}_horizontal"

        saveToGallery(src, origName)

        val out = File(cacheDir, "crop.mp4").also { if (it.exists()) it.delete() }
        val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(src)))
            .setEffects(Effects(emptyList(), listOf(cropEffect)))
            .build()
        val transformer = Transformer.Builder(this)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    saveToGallery(out, cropName)
                    src.delete(); out.delete()
                    status.text = "Salvo na galeria (Filmes/DualCam):\n$origName\n$cropName"
                    finishUi()
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    src.delete(); out.delete()
                    status.text = "Erro ao gerar o 2º formato: ${exportException.message}"
                    finishUi()
                }
            }).build()
        transformer.start(item, out.absolutePath)
    }

    private fun saveToGallery(file: File, name: String) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/DualCam")
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return
        contentResolver.openOutputStream(uri)?.use { os -> file.inputStream().use { it.copyTo(os) } }
    }

    private fun testConcurrentCameras() {
        if (Build.VERSION.SDK_INT < 30) {
            status.text = "Teste exige Android 11 ou mais novo"
            return
        }
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val combos = cm.concurrentCameraIds
        if (combos.isEmpty()) {
            status.text = "Nenhuma combinação de câmeras simultâneas suportada"
            return
        }
        val sb = StringBuilder("Combinações simultâneas suportadas (${combos.size}):\n")
        for (set in combos) {
            sb.append(set.joinToString(" + ") { id ->
                val facing = cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
                val lado = when (facing) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "frontal"
                    CameraCharacteristics.LENS_FACING_BACK -> "traseira"
                    else -> "externa"
                }
                "câmera $id ($lado)"
            }).append("\n")
        }
        status.text = sb.toString()
    }
}
