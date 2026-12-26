package com.legenda.ptbr

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.whispercpp.whisper.WhisperContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var btnPickVideo: MaterialButton
    private lateinit var btnExportSrt: MaterialButton
    private lateinit var txtStatus: TextView
    private lateinit var txtElapsed: TextView
    private lateinit var progressSpinner: CircularProgressIndicator
    private lateinit var progressTranslate: LinearProgressIndicator
    private lateinit var videoView: VideoView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var captions: List<Caption> = emptyList()
    private var srtContent: String = ""
    private var baseName: String = "legenda"

    // Enquanto true, um toque no botão só mostra um aviso: nunca deixamos o
    // botão "desaparecer" nem ficar com aparência quebrada (isEnabled=false
    // em alguns temas/launchers deixava o botão praticamente invisível).
    private var isProcessing = false
    private var processingStartMs = 0L

    private val subtitleUpdater = object : Runnable {
        override fun run() {
            val posMs = videoView.currentPosition.toLong()
            val current = captions.firstOrNull { posMs in it.startMs until it.endMs }
            txtLegendaView.text = current?.text.orEmpty()
            mainHandler.postDelayed(this, 150)
        }
    }

    private val elapsedUpdater = object : Runnable {
        override fun run() {
            if (!isProcessing) return
            val elapsedSec = (SystemClock.elapsedRealtime() - processingStartMs) / 1000
            txtElapsed.text = String.format(Locale.US, "%02d:%02d", elapsedSec / 60, elapsedSec % 60)
            mainHandler.postDelayed(this, 1000)
        }
    }

    private lateinit var txtLegendaView: TextView

    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) {
                if (isProcessing) {
                    Toast.makeText(this, R.string.toast_wait, Toast.LENGTH_SHORT).show()
                } else {
                    runPipeline(uri)
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnPickVideo = findViewById(R.id.btnPickVideo)
        btnExportSrt = findViewById(R.id.btnExportSrt)
        txtStatus = findViewById(R.id.txtStatus)
        txtElapsed = findViewById(R.id.txtElapsed)
        progressSpinner = findViewById(R.id.progressSpinner)
        progressTranslate = findViewById(R.id.progressTranslate)
        videoView = findViewById(R.id.videoView)
        txtLegendaView = findViewById(R.id.txtLegenda)

        btnPickVideo.setOnClickListener {
            if (isProcessing) {
                Toast.makeText(this, R.string.toast_wait, Toast.LENGTH_SHORT).show()
            } else {
                pickVideoLauncher.launch("video/*")
            }
        }
        btnExportSrt.setOnClickListener { exportSrt() }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(subtitleUpdater)
        mainHandler.removeCallbacks(elapsedUpdater)
        super.onDestroy()
    }

    private fun setProcessing(processing: Boolean) {
        isProcessing = processing
        if (processing) {
            processingStartMs = SystemClock.elapsedRealtime()
            btnPickVideo.text = getString(R.string.pick_video_processing)
            txtElapsed.visibility = View.VISIBLE
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            mainHandler.post(elapsedUpdater)
        } else {
            btnPickVideo.text = getString(R.string.pick_video)
            txtElapsed.visibility = View.GONE
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            mainHandler.removeCallbacks(elapsedUpdater)
        }
    }

    private fun runPipeline(uri: Uri) {
        setProcessing(true)
        progressSpinner.visibility = View.VISIBLE
        progressTranslate.visibility = View.GONE
        btnExportSrt.visibility = View.GONE
        txtLegendaView.text = ""
        captions = emptyList()
        baseName = queryDisplayName(uri)?.substringBeforeLast('.') ?: "legenda"

        lifecycleScope.launch {
            try {
                txtStatus.text = getString(R.string.status_extracting)
                val pcm = withContext(Dispatchers.Default) {
                    AudioExtractor.extractMono16kFloat(this@MainActivity, uri)
                }

                txtStatus.text = getString(R.string.status_transcribing)
                val whisperCtx = withContext(Dispatchers.IO) {
                    WhisperContext.createContextFromAsset(assets, "models/ggml-tiny.en.bin")
                }
                val segments = try {
                    whisperCtx.transcribeSegments(pcm)
                } finally {
                    withContext(Dispatchers.IO) { whisperCtx.release() }
                }

                if (segments.isEmpty()) {
                    txtStatus.text = getString(R.string.no_segments)
                    setProcessing(false)
                    progressSpinner.visibility = View.GONE
                    return@launch
                }

                progressSpinner.visibility = View.GONE
                progressTranslate.visibility = View.VISIBLE
                progressTranslate.progress = 0
                val translated = PtTranslator.translateAll(segments.map { it.text }) { done, total ->
                    mainHandler.post {
                        txtStatus.text = getString(R.string.status_translating, done, total)
                        progressTranslate.progress = (done * 100) / total
                    }
                }

                captions = segments.mapIndexed { i, seg ->
                    Caption(seg.startMs, seg.endMs, translated.getOrElse(i) { seg.text })
                }
                srtContent = SrtExporter.buildSrt(captions)

                progressTranslate.visibility = View.GONE
                txtStatus.text = getString(R.string.status_done)
                btnExportSrt.visibility = View.VISIBLE
                setProcessing(false)

                videoView.setVideoURI(uri)
                videoView.setOnPreparedListener { mp ->
                    mp.isLooping = false
                    videoView.start()
                    mainHandler.post(subtitleUpdater)
                }
                videoView.setOnCompletionListener {
                    txtLegendaView.text = ""
                }
            } catch (t: Throwable) {
                progressSpinner.visibility = View.GONE
                progressTranslate.visibility = View.GONE
                setProcessing(false)
                txtStatus.text = getString(R.string.status_error, t.message ?: t.toString())
            }
        }
    }

    private fun exportSrt() {
        if (srtContent.isBlank()) return
        val intent = SrtExporter.saveAndGetShareIntent(this, srtContent, baseName)
        startActivity(android.content.Intent.createChooser(intent, getString(R.string.export_srt)))
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
