package com.legenda.ptbr

import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Tradução inglês -> português inteiramente no dispositivo, via ML Kit
 * Translate. O modelo de tradução (uns 30 MB) é baixado uma única vez pelo
 * Google Play Services; depois disso a tradução roda offline, localmente.
 */
object PtTranslator {

    suspend fun translateAll(
        texts: List<String>,
        onProgress: (done: Int, total: Int) -> Unit
    ): List<String> {
        if (texts.isEmpty()) return emptyList()

        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.PORTUGUESE)
            .build()
        val translator: Translator = Translation.getClient(options)

        try {
            val conditions = DownloadConditions.Builder().build()
            translator.downloadModelIfNeeded(conditions).await()

            val results = ArrayList<String>(texts.size)
            for ((index, text) in texts.withIndex()) {
                val translated = if (text.isBlank()) "" else translator.translate(text).await()
                results.add(translated)
                onProgress(index + 1, texts.size)
            }
            return results
        } finally {
            translator.close()
        }
    }

    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result -> cont.resume(result) }
        addOnFailureListener { error -> cont.resumeWithException(error) }
    }
}
