package com.ftp240.kkulvis.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

class GeminiCoachEngine(private val apiKey: String) {
    private val client = OkHttpClient()
    private val reportUrl = "https://raw.githubusercontent.com/aroven850306-bit/fitness-data-sync/main/unified_coaching_state.json"

    suspend fun fetchLatestReportSummary(): String = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url("$reportUrl?t=${System.currentTimeMillis()}").build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@withContext "기본 백데이터 (FTP 197W, LTHR 147bpm)"
                val json = JSONObject(res.body?.string() ?: "{}")
                val l1 = json.optJSONObject("layer1_daily")
                val tb = json.optJSONObject("training_balance_latest")
                "준비도 ${l1?.optString("effective_grade", "B")}등급 · CTL ${tb?.optString("ctl", "30.2")} / ATL ${tb?.optString("atl", "30.5")} / TSB ${tb?.optString("tsb", "-0.3")}"
            }
        } catch (e: Exception) {
            "내장 백데이터 (CTL 30.2 / ATL 30.5 / TSB -0.3)"
        }
    }

    suspend fun askCoach(
        eventType: String,
        detail: String,
        reportSummary: String,
        power: Int,
        hr: Int,
        cadence: Int
    ): String = withContext(Dispatchers.IO) {
        val models = listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-2.5-flash-lite", "gemini-3.8-flash")
        val sys = "당신은 'FTP 240W 프로젝트' 전담 코치 '꿀비스'(라이더: 후니훈). 공식 FTP 197W, LTHR 147bpm. 백데이터: $reportSummary. 팀 카 무전처럼 2문장으로 간결하게 말하세요."
        val usr = "이벤트:$eventType / 내용:$detail / 현재 파워:${power}W, 심박:${hr}bpm, 케이던스:${cadence}rpm"

        val bodyJson = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sys))))
            put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", usr)))))
        }.toString()

        for (model in models) {
            try {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
                val req = Request.Builder()
                    .url(url)
                    .post(bodyJson.toRequestBody("application/json".toMediaType()))
                    .build()
                client.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@use
                    val reply = JSONObject(res.body?.string() ?: "{}")
                        .optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optString("text")
                    if (!reply.isNullOrBlank()) return@withContext reply.replace(Regex("[*#_`]"), "").trim()
                }
            } catch (_: Exception) {}
        }
        "현재 파워 ${power}W, 심박 ${hr}bpm입니다. 리듬을 유지하세요."
    }
}
