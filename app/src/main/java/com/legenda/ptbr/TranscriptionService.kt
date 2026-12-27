package com.legenda.ptbr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

sealed class ServiceState {
    object Idle : ServiceState()
    data class Running(val jobId: String, val title: String, val status: PipelineStatus) : ServiceState()
}

/**
 * Faz a transcrição + tradução em segundo plano, como um foreground service:
 * continua rodando mesmo que a Activity seja fechada (ou o app seja trocado
 * por outro), mostrando uma notificação de progresso o tempo todo e, ao
 * final, uma notificação avisando que o vídeo está pronto.
 */
class TranscriptionService : Service() {

    companion object {
        const val ACTION_START = "com.legenda.ptbr.action.START"
        const val ACTION_CANCEL = "com.legenda.ptbr.action.CANCEL"
        const val EXTRA_JOB_ID = "job_id"
        const val EXTRA_VIDEO_PATH = "video_path"
        const val EXTRA_TITLE = "title"

        private const val CHANNEL_PROGRESS = "legenda_progresso"
        private const val CHANNEL_RESULT = "legenda_resultado"
        private const val NOTIF_ID_PROGRESS = 1001
        private const val NOTIF_ID_RESULT = 1002

        fun startJob(context: Context, jobId: String, videoFile: File, title: String) {
            val intent = Intent(context, TranscriptionService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_JOB_ID, jobId)
                putExtra(EXTRA_VIDEO_PATH, videoFile.absolutePath)
                putExtra(EXTRA_TITLE, title)
            }
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        fun requestCancel(context: Context) {
            val intent = Intent(context, TranscriptionService::class.java).apply {
                action = ACTION_CANCEL
            }
            context.startService(intent)
        }
    }

    inner class LocalBinder : Binder() {
        val service: TranscriptionService get() = this@TranscriptionService
    }

    private val binder = LocalBinder()
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.Default + serviceJob)
    private var currentJob: Job? = null

    private val _state = MutableStateFlow<ServiceState>(ServiceState.Idle)
    val state: StateFlow<ServiceState> = _state.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> currentJob?.cancel()
            ACTION_START -> {
                val jobId = intent.getStringExtra(EXTRA_JOB_ID)
                val videoPath = intent.getStringExtra(EXTRA_VIDEO_PATH)
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "legenda"
                if (jobId != null && videoPath != null && currentJob?.isActive != true) {
                    beginJob(jobId, File(videoPath), title)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun beginJob(jobId: String, videoFile: File, title: String) {
        startForegroundCompat(buildProgressNotification(title, "Preparando…", null))
        HistoryStore.upsert(
            HistoryItem(id = jobId, title = title, createdAtMs = System.currentTimeMillis(), status = HistoryStatus.PROCESSING)
        )
        // Definido de forma síncrona (antes de lançar a corrotina) para que
        // quem estiver observando `state` nunca veja um "Idle" antigo entre
        // o pedido de início e o primeiro progresso real.
        _state.value = ServiceState.Running(jobId, title, PipelineStatus.Extracting)

        val estimatedChunks = estimateChunkCount(videoFile)

        currentJob = serviceScope.launch {
            val result = TranscriptionPipeline.run(applicationContext, videoFile, estimatedChunks) { status ->
                _state.value = ServiceState.Running(jobId, title, status)
                updateProgressNotification(title, status)
            }

            when (result) {
                is PipelineResult.Success -> {
                    val videoFileName = "video_$jobId.${videoFile.extension.ifBlank { "mp4" }}"
                    val storedVideo = File(HistoryStore.videosDir(), videoFileName)
                    try {
                        videoFile.copyTo(storedVideo, overwrite = true)
                    } catch (_: Exception) {
                        // segue sem o vídeo salvo; a legenda ainda fica no histórico
                    }
                    videoFile.delete()

                    val finalStatus = if (result.segments.isEmpty()) HistoryStatus.ERROR else HistoryStatus.DONE
                    HistoryStore.upsert(
                        HistoryItem(
                            id = jobId,
                            title = title,
                            createdAtMs = System.currentTimeMillis(),
                            status = finalStatus,
                            errorMessage = if (result.segments.isEmpty()) applicationContext.getString(R.string.no_segments) else null,
                            videoFileName = if (storedVideo.exists()) videoFileName else null,
                            segments = result.segments
                        )
                    )
                    notifyDone(jobId, title, success = result.segments.isNotEmpty(), message = null)
                }
                is PipelineResult.Error -> {
                    videoFile.delete()
                    HistoryStore.upsert(
                        HistoryItem(id = jobId, title = title, createdAtMs = System.currentTimeMillis(), status = HistoryStatus.ERROR, errorMessage = result.message)
                    )
                    notifyDone(jobId, title, success = false, message = result.message)
                }
            }

            _state.value = ServiceState.Idle
            stopForegroundCompat()
            stopSelf()
        }

        currentJob?.invokeOnCompletion { cause ->
            if (cause is kotlinx.coroutines.CancellationException) {
                videoFile.delete()
                HistoryStore.upsert(
                    HistoryItem(id = jobId, title = title, createdAtMs = System.currentTimeMillis(), status = HistoryStatus.ERROR, errorMessage = "Cancelado pelo usuário")
                )
                val mgr = getSystemService(NotificationManager::class.java)
                mgr.cancel(NOTIF_ID_PROGRESS)
                _state.value = ServiceState.Idle
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private fun estimateChunkCount(videoFile: File): Int? {
        return try {
            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(videoFile.absolutePath)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            retriever.release()
            durationMs?.let { (it / 30_000L).toInt().coerceAtLeast(1) }
        } catch (_: Exception) {
            null
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID_PROGRESS, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID_PROGRESS, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun updateProgressNotification(title: String, status: PipelineStatus) {
        val text = statusText(status)
        val progress = when (status) {
            is PipelineStatus.Transcribing -> status.chunkTotal?.let { total -> (status.chunkIndex * 100) / total.coerceAtLeast(1) }
            is PipelineStatus.Translating -> (status.done * 100) / status.total.coerceAtLeast(1)
            else -> null
        }
        val notification = buildProgressNotification(title, text, progress)
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIF_ID_PROGRESS, notification)
    }

    private fun statusText(status: PipelineStatus): String = when (status) {
        is PipelineStatus.Extracting -> getString(R.string.status_extracting)
        is PipelineStatus.Transcribing ->
            if (status.chunkTotal != null) "Transcrevendo… bloco ${status.chunkIndex}/${status.chunkTotal}"
            else "Transcrevendo… bloco ${status.chunkIndex}"
        is PipelineStatus.Translating -> getString(R.string.status_translating, status.done, status.total)
    }

    private fun buildProgressNotification(title: String, text: String, progressPercent: Int?): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = Intent(this, TranscriptionService::class.java).apply { action = ACTION_CANCEL }
        val cancelPending = PendingIntent.getService(
            this, 0, cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(pending)
            .addAction(0, "Cancelar", cancelPending)

        if (progressPercent != null) {
            builder.setProgress(100, progressPercent.coerceIn(0, 100), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun notifyDone(jobId: String, title: String, success: Boolean, message: String?) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_HISTORY_ID, jobId)
        }
        val pending = PendingIntent.getActivity(
            this, 1, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = if (success) "Pronto! Toque para assistir com legenda." else (message ?: "Não foi possível gerar a legenda.")
        val notification = NotificationCompat.Builder(this, CHANNEL_RESULT)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIF_ID_RESULT, notification)
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_PROGRESS, "Progresso da legenda", NotificationManager.IMPORTANCE_LOW)
        )
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_RESULT, "Legenda pronta", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    override fun onDestroy() {
        serviceJob.cancel()
        super.onDestroy()
    }
}
