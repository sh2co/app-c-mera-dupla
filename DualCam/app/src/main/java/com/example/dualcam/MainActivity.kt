package com.example.dualcam

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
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

@androidx.annotation.OptIn(UnstableApi::class)
class MainActivity : ComponentActivity() {

    private lateinit var preview: PreviewView
    private lateinit var timer: TextView
    private lateinit var status: TextView
    private lateinit var btnRec: Button
    private lateinit var btnTest: Button

    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var startMs = 0L
    private val handler = Handler(Looper.getMainLooper())

    private val tick = object : Runnable {
        override fun run() {
            val s = (SystemClock.elapsedRealtime() - startMs) / 1000
            timer.text = String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
            handler.postDelayed(this, 250)
        }
    }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
            if (r.values.all { it }) startCamera() else status.text = "Permissões negadas"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        preview = findViewById(R.id.preview)
        timer = findViewById(R.id.timer)
        status = findViewById(R.id.status)
        btnRec = findViewById(R.id.btnRec)
        btnTest = findViewById(R.id.btnTest)

        btnRec.setOnClickListener { if (recording == null) startRecording() else stopRecording() }
        btnTest.setOnClickListener { testConcurrentCameras() }

        val perms = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (perms.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) {
            startCamera()
        } else {
            permLauncher.launch(perms)
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val prev = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val recorder = Recorder.Builder()
                .setQualitySelector(
                    QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD))
                ).build()
            videoCapture = VideoCapture.withOutput(recorder)
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, prev, videoCapture)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun startRecording() {
        val vc = videoCapture ?: return
        val src = File(cacheDir, "src.mp4").also { if (it.exists()) it.delete() }
        val pending = vc.output.prepareRecording(this, FileOutputOptions.Builder(src).build())
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending.withAudioEnabled()
        }
        recording = pending.start(ContextCompat.getMainExecutor(this)) { ev ->
            if (ev is VideoRecordEvent.Finalize) {
                handler.removeCallbacks(tick)
                recording = null
                if (ev.hasError()) {
                    status.text = "Erro ao gravar (${ev.error})"
                    btnRec.text = "Gravar"
                } else {
                    processVideo(src)
                }
            }
        }
        startMs = SystemClock.elapsedRealtime()
        handler.post(tick)
        btnRec.text = "Parar"
        status.text = "Gravando..."
    }

    private fun stopRecording() {
        recording?.stop()
        btnRec.isEnabled = false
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
        val f = 0.3164f // 9/16 dividido por 16/9
        // Original já está em um formato; o outro é um corte central.
        val cropEffect: Effect = if (landscape) Crop(-f, f, -1f, 1f) else Crop(-1f, 1f, -f, f)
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
                    status.text = "Salvo na galeria (Filmes/DualCam):\n$origName\n$cropName"
                    btnRec.text = "Gravar"
                    btnRec.isEnabled = true
                    timer.text = "00:00"
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    status.text = "Erro ao gerar o 2º formato: ${exportException.message}"
                    btnRec.text = "Gravar"
                    btnRec.isEnabled = true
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
