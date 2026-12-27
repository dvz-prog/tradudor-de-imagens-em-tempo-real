package com.legenda.ptbr

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val TARGET_SAMPLE_RATE = 16000

/**
 * Reamostrador streaming: recebe blocos de áudio mono (floats) de tamanho
 * arbitrário, um de cada vez, e devolve o trecho já reamostrado que dá para
 * calcular com o que já foi recebido até agora. Mantém só um punhado de
 * variáveis de estado entre blocos (nunca o áudio inteiro), então funciona
 * para vídeos de qualquer duração sem explodir a memória.
 */
private class StreamingResampler(fromRate: Int, toRate: Int) {
    private val ratio = toRate.toDouble() / fromRate.toDouble()
    private var globalInputIndex = 0L
    private var nextOutputIndex = 0L
    private var prevSample = 0f
    private var hasPrevSample = false

    fun feed(input: FloatArray): FloatArray {
        if (ratio == 1.0) {
            // Mesma taxa de amostragem: não precisa reamostrar (sempre, não
            // só no primeiro bloco).
            nextOutputIndex += input.size
            globalInputIndex += input.size
            if (input.isNotEmpty()) {
                prevSample = input[input.size - 1]
                hasPrevSample = true
            }
            return input
        }

        val blockStart = globalInputIndex
        val blockEnd = globalInputIndex + input.size
        val out = ArrayList<Float>((input.size * ratio).toInt() + 2)
        while (true) {
            val pos = nextOutputIndex / ratio
            val i0 = kotlin.math.floor(pos).toLong()
            val i1 = i0 + 1
            if (i1 >= blockEnd) break
            if (i0 < 0) { nextOutputIndex++; continue }
            val s0 = sampleAt(i0, blockStart, input)
            val s1 = sampleAt(i1, blockStart, input)
            val frac = (pos - i0).toFloat()
            out.add(s0 + (s1 - s0) * frac)
            nextOutputIndex++
        }
        if (input.isNotEmpty()) {
            prevSample = input[input.size - 1]
            hasPrevSample = true
        }
        globalInputIndex = blockEnd
        return out.toFloatArray()
    }

    private fun sampleAt(globalIdx: Long, blockStart: Long, input: FloatArray): Float {
        return if (globalIdx < blockStart) prevSample else input[(globalIdx - blockStart).toInt()]
    }
}

object AudioExtractor {

    /**
     * Decodifica a trilha de áudio do vídeo e emite trechos (mono, 16 kHz,
     * float em [-1,1]) de aproximadamente [chunkDurationMs] cada, à medida
     * que vão ficando prontos. Isso processa vídeos de qualquer tamanho com
     * memória praticamente constante (ao contrário de carregar o áudio
     * inteiro de uma vez, que para um vídeo de 1h pode passar de meio
     * gigabyte e travar ou derrubar o app).
     */
    fun extractChunks(context: Context, uri: Uri, chunkDurationMs: Long): Flow<FloatArray> = flow {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)

        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                trackIndex = i
                format = f
                break
            }
        }
        require(trackIndex >= 0 && format != null) { "O vídeo não tem trilha de áudio" }

        extractor.selectTrack(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val resampler = StreamingResampler(sampleRate, TARGET_SAMPLE_RATE)
        val chunkTargetSamples = (TARGET_SAMPLE_RATE * chunkDurationMs / 1000).toInt().coerceAtLeast(1)
        val pending = ArrayList<Float>(chunkTargetSamples + 4096)

        try {
            val bufferInfo = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false
            val timeoutUs = 10_000L

            while (!sawOutputEos) {
                // Sem isso, um cancelamento (por exemplo, o timeout de
                // segurança do pipeline) nunca seria percebido no meio da
                // decodificação, já que este laço não tem nenhum ponto de
                // suspensão: o app ficaria preso aqui mesmo depois do
                // temporizador "estourar".
                currentCoroutineContext().ensureActive()

                if (!sawInputEos) {
                    val inIndex = codec.dequeueInputBuffer(timeoutUs)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEos = true
                        } else {
                            val presentationTimeUs = extractor.sampleTime
                            codec.queueInputBuffer(inIndex, 0, sampleSize, presentationTimeUs, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
                if (outIndex >= 0) {
                    if (bufferInfo.size > 0) {
                        val outBuf = codec.getOutputBuffer(outIndex)!!
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        val mono = toMonoFloat(outBuf, bufferInfo.size, channelCount)
                        val resampled = resampler.feed(mono)
                        for (sample in resampled) pending.add(sample)

                        while (pending.size >= chunkTargetSamples) {
                            val chunk = FloatArray(chunkTargetSamples)
                            for (i in 0 until chunkTargetSamples) chunk[i] = pending[i]
                            pending.subList(0, chunkTargetSamples).clear()
                            emit(chunk)
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        sawOutputEos = true
                    }
                }
            }

            if (pending.isNotEmpty()) {
                emit(pending.toFloatArray())
            }
        } finally {
            codec.stop()
            codec.release()
            extractor.release()
        }
    }

    private fun toMonoFloat(buffer: ByteBuffer, byteSize: Int, channelCount: Int): FloatArray {
        val bb = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val totalShorts = byteSize / 2
        val frameCount = totalShorts / channelCount
        val out = FloatArray(frameCount)
        for (frame in 0 until frameCount) {
            var sum = 0
            for (ch in 0 until channelCount) sum += bb.short.toInt()
            out[frame] = (sum / channelCount) / 32768.0f
        }
        return out
    }
}
