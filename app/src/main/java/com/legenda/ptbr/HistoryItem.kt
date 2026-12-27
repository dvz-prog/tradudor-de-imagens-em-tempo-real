package com.legenda.ptbr

import org.json.JSONArray
import org.json.JSONObject

enum class HistoryStatus { PROCESSING, DONE, ERROR }

data class HistorySegment(val startMs: Long, val endMs: Long, val text: String)

data class HistoryItem(
    val id: String,
    val title: String,
    val createdAtMs: Long,
    val status: HistoryStatus,
    val errorMessage: String? = null,
    val videoFileName: String? = null,
    val segments: List<HistorySegment> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("createdAtMs", createdAtMs)
        put("status", status.name)
        put("errorMessage", errorMessage)
        put("videoFileName", videoFileName)
        val arr = JSONArray()
        segments.forEach { seg ->
            arr.put(
                JSONObject().apply {
                    put("startMs", seg.startMs)
                    put("endMs", seg.endMs)
                    put("text", seg.text)
                }
            )
        }
        put("segments", arr)
    }

    companion object {
        fun fromJson(obj: JSONObject): HistoryItem {
            val segArr = obj.optJSONArray("segments") ?: JSONArray()
            val segs = (0 until segArr.length()).map { i ->
                val s = segArr.getJSONObject(i)
                HistorySegment(s.getLong("startMs"), s.getLong("endMs"), s.getString("text"))
            }
            return HistoryItem(
                id = obj.getString("id"),
                title = obj.getString("title"),
                createdAtMs = obj.getLong("createdAtMs"),
                status = HistoryStatus.valueOf(obj.getString("status")),
                errorMessage = obj.optString("errorMessage").ifEmpty { null },
                videoFileName = obj.optString("videoFileName").ifEmpty { null },
                segments = segs
            )
        }
    }
}
