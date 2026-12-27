package com.legenda.ptbr

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryActivity : AppCompatActivity() {

    private lateinit var container: android.widget.LinearLayout
    private lateinit var txtEmpty: TextView
    private var pendingDownloadItem: HistoryItem? = null

    private val storagePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val item = pendingDownloadItem
            pendingDownloadItem = null
            if (granted && item != null) downloadToGallery(item)
            else if (!granted) Toast.makeText(this, R.string.history_download_failure, Toast.LENGTH_SHORT).show()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        container = findViewById(R.id.historyContainer)
        txtEmpty = findViewById(R.id.txtEmpty)
        HistoryStore.init(applicationContext)

        lifecycleScope.launch {
            HistoryStore.itemsFlow.collect { items -> render(items) }
        }
    }

    private fun render(items: List<HistoryItem>) {
        container.removeAllViews()
        txtEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        val inflater = LayoutInflater.from(this)
        val dateFormat = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("pt", "BR"))

        items.forEach { item ->
            val row = inflater.inflate(R.layout.item_history, container, false)
            row.findViewById<TextView>(R.id.txtItemTitle).text = item.title
            val statusLabel = when (item.status) {
                HistoryStatus.PROCESSING -> "processando…"
                HistoryStatus.DONE -> "pronto"
                HistoryStatus.ERROR -> item.errorMessage ?: "erro"
            }
            row.findViewById<TextView>(R.id.txtItemSubtitle).text =
                "${dateFormat.format(Date(item.createdAtMs))} · $statusLabel"

            row.setOnClickListener {
                if (item.status == HistoryStatus.DONE) {
                    startActivity(
                        Intent(this, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP
                            putExtra(MainActivity.EXTRA_OPEN_HISTORY_ID, item.id)
                        }
                    )
                }
            }

            val btnDownload = row.findViewById<View>(R.id.btnItemDownload)
            val hasVideo = HistoryStore.videoFileFor(item) != null
            btnDownload.isEnabled = hasVideo
            btnDownload.alpha = if (hasVideo) 1f else 0.4f
            btnDownload.setOnClickListener { requestDownload(item) }

            row.findViewById<View>(R.id.btnItemDelete).setOnClickListener { confirmDelete(item) }

            container.addView(row)
        }
    }

    private fun requestDownload(item: HistoryItem) {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownloadItem = item
            storagePermissionLauncher.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        downloadToGallery(item)
    }

    private fun downloadToGallery(item: HistoryItem) {
        val videoFile = HistoryStore.videoFileFor(item) ?: run {
            Toast.makeText(this, R.string.history_download_failure, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                GalleryExporter.saveVideoToGallery(applicationContext, videoFile, item.title)
            }
            Toast.makeText(
                this@HistoryActivity,
                if (ok) R.string.history_download_success else R.string.history_download_failure,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun confirmDelete(item: HistoryItem) {
        AlertDialog.Builder(this)
            .setTitle(R.string.history_delete_confirm_title)
            .setMessage(R.string.history_delete_confirm_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.confirm) { _, _ -> HistoryStore.delete(item.id) }
            .show()
    }
}
