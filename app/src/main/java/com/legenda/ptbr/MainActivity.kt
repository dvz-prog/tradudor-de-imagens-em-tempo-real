package com.legenda.ptbr

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.VideoView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.whispercpp.whisper.WhisperContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var btnPickVideo: Button
    private lateinit var btnExportSrt: Button
    private lateinit var txtStatus: TextView
    private lateinit var txtLegenda: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var videoView: VideoView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var captions: List<Caption> = emptyList()
    private var srtContent: String = ""
    private var baseName: String = "legenda"

    private val subtitleUpdater = object : Runnable {
        override fun run() {
            val posMs = videoView.currentPosition.toLong()
            val current = captions.firstOrNull { posMs in it.startMs until it.endMs }
            txtLegenda.text = current?.text.orEmpty()
            mainHandler.postDelayed(this, 150)
        }
    }

    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) runPipeline(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnPickVideo = findViewById(R.id.btnPickVideo)
        btnExportSrt = findViewById(R.id.btnExportSrt)
        txtStatus = findViewById(R.id.txtStatus)
        txtLegenda = findViewById(R.id.txtLegenda)
        progressBar = findViewById(R.id.progressBar)
        videoView = findViewById(R.id.videoView)

        btnPickVideo.setOnClickListener { pickVideoLauncher.launch("video/*") }
        btnExportSrt.setOnClickListener { exportSrt() }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(subtitleUpdater)
        super.onDestroy()
    }

    private fun runPipeline(uri: Uri) {
        btnPickVideo.isEnabled = false
        btnExportSrt.visibility = android.view.View.GONE
        progressBar.visibility = android.view.View.GONE
        txtLegenda.text = ""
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
                    btnPickVideo.isEnabled = true
                    return@launch
                }

                progressBar.visibility = android.view.View.VISIBLE
                progressBar.progress = 0
                val translated = PtTranslator.translateAll(segments.map { it.text }) { done, total ->
                    mainHandler.post {
                        txtStatus.text = getString(R.string.status_translating, done, total)
                        progressBar.progress = (done * 100) / total
                    }
                }

                captions = segments.mapIndexed { i, seg ->
                    Caption(seg.startMs, seg.endMs, translated.getOrElse(i) { seg.text })
                }
                srtContent = SrtExporter.buildSrt(captions)

                progressBar.visibility = android.view.View.GONE
                txtStatus.text = getString(R.string.status_done)
                btnExportSrt.visibility = android.view.View.VISIBLE
                btnPickVideo.isEnabled = true

                videoView.setVideoURI(uri)
                videoView.setOnPreparedListener { mp ->
                    mp.isLooping = false
                    videoView.start()
                    mainHandler.post(subtitleUpdater)
                }
                videoView.setOnCompletionListener {
                    txtLegenda.text = ""
                }
            } catch (t: Throwable) {
                progressBar.visibility = android.view.View.GONE
                btnPickVideo.isEnabled = true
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
