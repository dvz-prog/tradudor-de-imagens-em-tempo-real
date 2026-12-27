package com.legenda.ptbr

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.View
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_OPEN_HISTORY_ID = "open_history_id"
    }

    private lateinit var btnPickVideo: MaterialButton
    private lateinit var btnExportSrt: MaterialButton
    private lateinit var btnHistory: MaterialButton
    private lateinit var txtStatus: TextView
    private lateinit var txtElapsed: TextView
    private lateinit var progressSpinner: CircularProgressIndicator
    private lateinit var progressTranslate: LinearProgressIndicator
    private lateinit var videoView: VideoView
    private lateinit var txtLegendaView: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var captions: List<Caption> = emptyList()
    private var srtContent: String = ""
    private var baseName: String = "legenda"
    private var activeJobId: String? = null

    private var service: TranscriptionService? = null
    private var bound = false
    private var processingStartMs = 0L

    private var stateCollectorJob: kotlinx.coroutines.Job? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as TranscriptionService.LocalBinder).service
            service = s
            bound = true
            // onStart/onStop faz bind/unbind a cada vez que o app volta para
            // primeiro plano; sem cancelar o coletor anterior, cada ciclo
            // empilhava mais um observador do mesmo StateFlow.
            stateCollectorJob?.cancel()
            stateCollectorJob = lifecycleScope.launch {
                s.state.collect { state -> applyServiceState(state) }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            service = null
            stateCollectorJob?.cancel()
            stateCollectorJob = null
        }
    }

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
            if (activeJobId == null) return
            val elapsedSec = (SystemClock.elapsedRealtime() - processingStartMs) / 1000
            txtElapsed.text = String.format(Locale.US, "%02d:%02d", elapsedSec / 60, elapsedSec % 60)
            mainHandler.postDelayed(this, 1000)
        }
    }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* segue de qualquer forma */ }

    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) {
                if (activeJobId != null) {
                    Toast.makeText(this, R.string.toast_wait, Toast.LENGTH_SHORT).show()
                } else {
                    startNewJob(uri)
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        HistoryStore.init(applicationContext)

        btnPickVideo = findViewById(R.id.btnPickVideo)
        btnExportSrt = findViewById(R.id.btnExportSrt)
        btnHistory = findViewById(R.id.btnHistory)
        txtStatus = findViewById(R.id.txtStatus)
        txtElapsed = findViewById(R.id.txtElapsed)
        progressSpinner = findViewById(R.id.progressSpinner)
        progressTranslate = findViewById(R.id.progressTranslate)
        videoView = findViewById(R.id.videoView)
        txtLegendaView = findViewById(R.id.txtLegenda)

        btnPickVideo.setOnClickListener {
            if (activeJobId != null) {
                Toast.makeText(this, R.string.toast_wait, Toast.LENGTH_SHORT).show()
            } else {
                requestNotificationPermissionIfNeeded()
                pickVideoLauncher.launch("video/*")
            }
        }
        btnExportSrt.setOnClickListener { exportSrt() }
        btnHistory.setOnClickListener { startActivity(Intent(this, HistoryActivity::class.java)) }

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val historyId = intent?.getStringExtra(EXTRA_OPEN_HISTORY_ID) ?: return
        val item = HistoryStore.get(historyId) ?: return
        if (item.status == HistoryStatus.DONE) showHistoryItem(item)
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, TranscriptionService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(subtitleUpdater)
        mainHandler.removeCallbacks(elapsedUpdater)
        super.onDestroy()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun startNewJob(uri: Uri) {
        btnExportSrt.visibility = View.GONE
        txtLegendaView.text = ""
        captions = emptyList()
        videoView.stopPlayback()
        val title = queryDisplayName(uri) ?: "video"
        baseName = title.substringBeforeLast('.')
        setUiProcessing(true)
        txtStatus.text = getString(R.string.status_extracting)
        progressSpinner.visibility = View.VISIBLE
        progressTranslate.visibility = View.GONE

        lifecycleScope.launch {
            val jobId = UUID.randomUUID().toString()
            val extension = resolveExtension(uri)
            val localFile = File(cacheDir, "picked_$jobId.$extension")
            val copied = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use { input ->
                        localFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    true
                } catch (_: Exception) {
                    false
                }
            }
            if (!copied || !localFile.exists()) {
                setUiProcessing(false)
                progressSpinner.visibility = View.GONE
                txtStatus.text = getString(R.string.status_error, "não foi possível ler o vídeo escolhido")
                return@launch
            }

            activeJobId = jobId
            TranscriptionService.startJob(applicationContext, jobId, localFile, title)
        }
    }

    private fun applyServiceState(state: ServiceState) {
        when (state) {
            is ServiceState.Idle -> {
                if (activeJobId != null) {
                    // o job que a Activity disparou terminou (ou nenhum está rodando);
                    // o resultado final chega pelo histórico/notificação.
                    val id = activeJobId
                    activeJobId = null
                    setUiProcessing(false)
                    progressSpinner.visibility = View.GONE
                    progressTranslate.visibility = View.GONE
                    id?.let { loadResultFromHistory(it) }
                } else {
                    // Nenhum job em andamento e esta Activity não iniciou
                    // nenhum: se há algo "processando" no histórico, é
                    // porque o serviço anterior morreu (processo encerrado
                    // pelo sistema/fabricante) antes de terminar. Marca como
                    // erro em vez de deixar "processando" para sempre.
                    HistoryStore.markStaleProcessingAsError()
                }
            }
            is ServiceState.Running -> {
                activeJobId = state.jobId
                setUiProcessing(true)
                when (val status = state.status) {
                    is PipelineStatus.Extracting -> {
                        txtStatus.text = getString(R.string.status_extracting)
                        progressSpinner.visibility = View.VISIBLE
                        progressTranslate.visibility = View.GONE
                    }
                    is PipelineStatus.Transcribing -> {
                        txtStatus.text = if (status.chunkTotal != null)
                            "Transcrevendo… bloco ${status.chunkIndex}/${status.chunkTotal}"
                        else "Transcrevendo… bloco ${status.chunkIndex}"
                        progressSpinner.visibility = View.VISIBLE
                        progressTranslate.visibility = View.GONE
                    }
                    is PipelineStatus.Translating -> {
                        txtStatus.text = getString(R.string.status_translating, status.done, status.total)
                        progressSpinner.visibility = View.GONE
                        progressTranslate.visibility = View.VISIBLE
                        progressTranslate.progress = (status.done * 100) / status.total.coerceAtLeast(1)
                    }
                }
            }
        }
    }

    private fun loadResultFromHistory(jobId: String) {
        val item = HistoryStore.get(jobId) ?: return
        when (item.status) {
            HistoryStatus.DONE -> showHistoryItem(item)
            HistoryStatus.ERROR -> txtStatus.text = getString(R.string.status_error, item.errorMessage ?: "")
            HistoryStatus.PROCESSING -> {}
        }
    }

    private fun showHistoryItem(item: HistoryItem) {
        captions = item.segments.map { Caption(it.startMs, it.endMs, it.text) }
        srtContent = SrtExporter.buildSrt(captions)
        baseName = item.title.substringBeforeLast('.')
        txtStatus.text = getString(R.string.status_done)
        btnExportSrt.visibility = if (srtContent.isNotBlank()) View.VISIBLE else View.GONE

        val videoFile = HistoryStore.videoFileFor(item)
        if (videoFile != null) {
            videoView.setVideoURI(Uri.fromFile(videoFile))
            videoView.setOnPreparedListener { mp ->
                mp.isLooping = false
                videoView.start()
                mainHandler.post(subtitleUpdater)
            }
            videoView.setOnCompletionListener { txtLegendaView.text = "" }
        }
    }

    private fun setUiProcessing(processing: Boolean) {
        if (processing) {
            processingStartMs = SystemClock.elapsedRealtime()
            btnPickVideo.text = getString(R.string.pick_video_processing)
            txtElapsed.visibility = View.VISIBLE
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            mainHandler.removeCallbacks(elapsedUpdater)
            mainHandler.post(elapsedUpdater)
        } else {
            btnPickVideo.text = getString(R.string.pick_video)
            txtElapsed.visibility = View.GONE
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            mainHandler.removeCallbacks(elapsedUpdater)
        }
    }

    private fun exportSrt() {
        if (srtContent.isBlank()) return
        val intent = SrtExporter.saveAndGetShareIntent(this, srtContent, baseName)
        startActivity(Intent.createChooser(intent, getString(R.string.export_srt)))
    }

    private fun resolveExtension(uri: Uri): String {
        val mime = contentResolver.getType(uri)
        val fromMime = mime?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        if (!fromMime.isNullOrBlank()) return fromMime
        val name = queryDisplayName(uri)
        val fromName = name?.substringAfterLast('.', "")
        return if (!fromName.isNullOrBlank()) fromName else "mp4"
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
