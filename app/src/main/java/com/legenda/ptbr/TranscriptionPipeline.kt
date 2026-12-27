package com.legenda.ptbr

import android.content.Context
import android.net.Uri
import com.whispercpp.whisper.WhisperContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

sealed class PipelineStatus {
    object Extracting : PipelineStatus()
    data class Transcribing(val chunkIndex: Int, val chunkTotal: Int?) : PipelineStatus()
    data class Translating(val done: Int, val total: Int) : PipelineStatus()
}

sealed class PipelineResult {
    data class Success(val segments: List<HistorySegment>, val srt: String) : PipelineResult()
    data class Error(val message: String) : PipelineResult()
}

private const val CHUNK_DURATION_MS = 30_000L

// Tempo máximo tolerado por bloco de ~30s de áudio (extração + transcrição
// daquele bloco). Generoso o bastante mesmo sem otimização nenhuma, mas
// finito: se travar de verdade (ex: algum vídeo com faixa de áudio que o
// decodificador do aparelho não consegue drenar direito), o usuário recebe
// um erro claro em vez de ficar esperando para sempre sem nenhum retorno.
private const val MAX_MS_PER_CHUNK = 3 * 60_000L
private const val MIN_TOTAL_TIMEOUT_MS = 10 * 60_000L
private const val MAX_TOTAL_TIMEOUT_MS = 90 * 60_000L

/**
 * Todo o trabalho pesado (extrair áudio, transcrever com whisper.cpp,
 * traduzir com ML Kit) isolado da UI, para poder ser chamado tanto de uma
 * Activity quanto do TranscriptionService (que roda em segundo plano, mesmo
 * com o app fechado).
 *
 * O áudio é processado em blocos de ~30s: isso evita carregar o vídeo
 * inteiro na memória (o que travava/derrubava o app em vídeos longos) e dá
 * um progresso real a cada bloco, em vez de ficar "parado" minutos sem
 * nenhum feedback. Também existe um limite de tempo total: se o
 * processamento travar de verdade por qualquer motivo, ele é interrompido
 * com uma mensagem de erro em vez de rodar para sempre.
 */
object TranscriptionPipeline {

    suspend fun run(
        context: Context,
        videoFile: File,
        estimatedTotalChunks: Int?,
        onStatus: (PipelineStatus) -> Unit
    ): PipelineResult {
        val overallTimeoutMs = ((estimatedTotalChunks ?: 20) * MAX_MS_PER_CHUNK)
            .coerceIn(MIN_TOTAL_TIMEOUT_MS, MAX_TOTAL_TIMEOUT_MS)

        var whisperCtx: WhisperContext? = null
        try {
            val result = withTimeoutOrNull(overallTimeoutMs) {
                onStatus(PipelineStatus.Extracting)
                whisperCtx = withContext(Dispatchers.IO) {
                    WhisperContext.createContextFromAsset(context.assets, "models/ggml-tiny.en.bin")
                }

                val allSegments = ArrayList<HistorySegment>()
                var chunkIndex = 0
                AudioExtractor.extractChunks(context, Uri.fromFile(videoFile), CHUNK_DURATION_MS)
                    .collect { chunkPcm ->
                        chunkIndex++
                        onStatus(PipelineStatus.Transcribing(chunkIndex, estimatedTotalChunks))
                        if (chunkPcm.isNotEmpty()) {
                            val segments = whisperCtx!!.transcribeSegments(chunkPcm)
                            val offsetMs = (chunkIndex - 1) * CHUNK_DURATION_MS
                            segments.forEach { seg ->
                                allSegments.add(HistorySegment(seg.startMs + offsetMs, seg.endMs + offsetMs, seg.text))
                            }
                        }
                    }

                if (allSegments.isEmpty()) {
                    return@withTimeoutOrNull PipelineResult.Success(emptyList(), "")
                }

                onStatus(PipelineStatus.Translating(0, allSegments.size))
                val translated = PtTranslator.translateAll(allSegments.map { it.text }) { done, total ->
                    onStatus(PipelineStatus.Translating(done, total))
                }

                val finalSegments = allSegments.mapIndexed { i, seg ->
                    HistorySegment(seg.startMs, seg.endMs, translated.getOrElse(i) { seg.text })
                }
                val srt = SrtExporter.buildSrt(finalSegments.map { Caption(it.startMs, it.endMs, it.text) })
                PipelineResult.Success(finalSegments, srt)
            }
            return result ?: PipelineResult.Error(
                "Tempo esgotado depois de ${overallTimeoutMs / 60_000} minutos processando. " +
                    "O vídeo pode ser muito longo ou ter um formato de áudio com o qual o " +
                    "aparelho teve dificuldade."
            )
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            return PipelineResult.Error(t.message ?: t.toString())
        } finally {
            whisperCtx?.let { ctx -> withContext(Dispatchers.IO + NonCancellable) { ctx.release() } }
        }
    }
}
