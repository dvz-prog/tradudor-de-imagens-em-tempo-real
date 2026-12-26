package com.legenda.ptbr

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale

data class Caption(val startMs: Long, val endMs: Long, val text: String)

object SrtExporter {

    fun buildSrt(captions: List<Caption>): String {
        val sb = StringBuilder()
        captions.forEachIndexed { index, c ->
            if (c.text.isBlank()) return@forEachIndexed
            sb.append(index + 1).append('\n')
            sb.append(formatTimestamp(c.startMs)).append(" --> ").append(formatTimestamp(c.endMs)).append('\n')
            sb.append(c.text.trim()).append('\n')
            sb.append('\n')
        }
        return sb.toString()
    }

    fun saveAndGetShareIntent(context: Context, srtContent: String, baseName: String): Intent {
        val dir = File(context.getExternalFilesDir(null), "legendas").apply { mkdirs() }
        val safeName = baseName.ifBlank { "legenda" }.replace(Regex("[^A-Za-z0-9_\\-]"), "_")
        val file = File(dir, "$safeName.srt")
        file.writeText(srtContent)

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun formatTimestamp(ms: Long): String {
        val h = ms / 3_600_000
        val m = (ms % 3_600_000) / 60_000
        val s = (ms % 60_000) / 1000
        val millis = ms % 1000
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, millis)
    }
}
