package com.ftp240.kkulvis.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiCoachEngine(private val apiKey: String) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    // 기본 모델: gemini-3.5-flash-lite (500 RPD) -> 폴백: gemini-3.1-flash-lite (500 RPD)
    private val models = listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite")

    suspend fun askCoach(
        eventType: String,
        detail: String,
        reportSummary: String,
        power: Int,
        hr: Int,
        cadence: Int,
        systemPrompt: String = "",
        temperature: Double = 0.65,
        preferredModels: List<String>? = null
    ): String = withContext(Dispatchers.IO) {
        val cleanedKey = apiKey.trim()
        if (cleanedKey.isBlank()) {
            return@withContext "[API 오류] Gemini API 키가 비어 있습니다. 설정에서 키를 입력해 주세요."
        }

        val userPrompt = buildString {
            appendLine("[이벤트] $eventType")
            appendLine("[라이더 요청/상황] $detail")
            appendLine("[순간 센서] 파워 ${power}W | 심박 ${hr}bpm | 케이던스 ${cadence}rpm")
            appendLine()
            appendLine("[백그라운드 & 실시간 주행 데이터]")
            appendLine(reportSummary)
        }

        val effectiveSystem = systemPrompt.ifBlank {
            "당신은 풍부한 실전 경험을 가진 사이클링 전문 코치 '꿀비스'입니다. " +
                "항상 제공된 실제 수치를 근거로 간결하고 실용적인 한국어 무전 코칭(2~3문장)을 제공하세요."
        }

        val payload = JSONObject().apply {
            put("system_instruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", effectiveSystem)))
            })
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", temperature.coerceIn(0.1, 1.2))
                put("maxOutputTokens", 320)
            })
        }

        val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        var lastError = ""
        val targetModels = if (!preferredModels.isNullOrEmpty()) preferredModels else models

        for (model in targetModels) {
            try {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$cleanedKey"
                val request = Request.Builder()
                    .url(url)
                    .post(body)
                    .build()

                client.newCall(request).execute().use { resp ->
                    val respText = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        val json = JSONObject(respText)
                        val text = json.optJSONArray("candidates")
                            ?.optJSONObject(0)
                            ?.optJSONObject("content")
                            ?.optJSONArray("parts")
                            ?.optJSONObject(0)
                            ?.optString("text")
                            ?.trim()
                        if (!text.isNullOrBlank()) {
                            return@withContext text
                        }
                        lastError = "$model 응답 본문이 비어 있습니다."
                    } else {
                        val errMsg = try {
                            JSONObject(respText).optJSONObject("error")?.optString("message").orEmpty()
                        } catch (_: Exception) {
                            respText.take(120)
                        }
                        lastError = "$model HTTP ${resp.code}: $errMsg"
                    }
                }
            } catch (e: Exception) {
                lastError = "$model 네트워크/예외: ${e.message}"
            }
        }

        "[API 오류] $lastError"
    }
}
