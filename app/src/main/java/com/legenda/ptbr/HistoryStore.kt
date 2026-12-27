package com.legenda.ptbr

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import java.io.File

/**
 * Histórico de vídeos processados, persistido em um arquivo JSON simples em
 * armazenamento privado do app. Serve tanto a Activity (lista/tela) quanto o
 * Service em segundo plano, então o estado sempre reflete o que está
 * acontecendo mesmo que o app tenha sido fechado e reaberto.
 */
object HistoryStore {
    private lateinit var appContext: Context
    private lateinit var historyFile: File

    val itemsFlow = MutableStateFlow<List<HistoryItem>>(emptyList())

    @Synchronized
    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        historyFile = File(appContext.filesDir, "history.json")
        itemsFlow.value = load()
    }

    @Synchronized
    fun upsert(item: HistoryItem) {
        val current = itemsFlow.value.toMutableList()
        val idx = current.indexOfFirst { it.id == item.id }
        if (idx >= 0) current[idx] = item else current.add(item)
        itemsFlow.value = current.sortedByDescending { it.createdAtMs }
        persist()
    }

    @Synchronized
    fun get(id: String): HistoryItem? = itemsFlow.value.firstOrNull { it.id == id }

    /**
     * Marca como erro qualquer item que ficou com status "processando" sem
     * nenhum serviço realmente rodando — sinal de que o processo foi
     * encerrado (pelo sistema, pela otimização de bateria do fabricante, ou
     * porque o app foi fechado à força) no meio da transcrição. Sem isso,
     * o item ficava "processando" para sempre e, ao escolher o vídeo de
     * novo, um job novo começava do zero sem nenhuma explicação do porquê.
     */
    @Synchronized
    fun markStaleProcessingAsError() {
        val stale = itemsFlow.value.filter { it.status == HistoryStatus.PROCESSING }
        if (stale.isEmpty()) return
        val current = itemsFlow.value.toMutableList()
        stale.forEach { item ->
            val idx = current.indexOfFirst { it.id == item.id }
            if (idx >= 0) {
                current[idx] = item.copy(
                    status = HistoryStatus.ERROR,
                    errorMessage = "Interrompido: o app foi fechado ou encerrado pelo sistema antes de terminar. Tente de novo."
                )
            }
        }
        itemsFlow.value = current.sortedByDescending { it.createdAtMs }
        persist()
    }

    @Synchronized
    fun delete(id: String) {
        val item = get(id)
        item?.videoFileName?.let { File(videosDir(), it).delete() }
        itemsFlow.value = itemsFlow.value.filterNot { it.id == id }
        persist()
    }

    fun videosDir(): File = File(appContext.filesDir, "videos").apply { mkdirs() }

    fun videoFileFor(item: HistoryItem): File? =
        item.videoFileName?.let { name ->
            File(videosDir(), name).takeIf { it.exists() }
        }

    private fun persist() {
        val arr = JSONArray()
        itemsFlow.value.forEach { arr.put(it.toJson()) }
        historyFile.writeText(arr.toString())
    }

    private fun load(): List<HistoryItem> {
        if (!historyFile.exists()) return emptyList()
        return try {
            val arr = JSONArray(historyFile.readText())
            (0 until arr.length()).map { HistoryItem.fromJson(arr.getJSONObject(it)) }
                .sortedByDescending { it.createdAtMs }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
