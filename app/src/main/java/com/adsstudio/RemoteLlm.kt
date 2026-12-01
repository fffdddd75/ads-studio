package com.adsstudio

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * OpenAI-совместимый клиент для FreeLLMAPI и других /v1 API.
 *
 * Приложение отправляет те же промпты, что и локальным агентам, но без
 * ChatML-обёртки: она разбирается в обычные сообщения system/user. Это позволяет
 * использовать более сильные модели, а локальная 0.5B остаётся запасным вариантом.
 */
class RemoteLlm(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String
) {

    suspend fun generate(prompt: String): String = withContext(Dispatchers.IO) {
        val key = apiKey.trim()
        if (key.isBlank()) error("Не указан ключ FreeLLMAPI")

        val connection = (URL(endpoint(baseUrl)).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 180_000
            doInput = true
            doOutput = true
            setRequestProperty("Authorization", "Bearer $key")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "AdsStudio/0.5.10")
        }

        val body = JSONObject().apply {
            put("model", model.trim().ifBlank { "auto" })
            put("messages", messagesFromPrompt(prompt))
            put("temperature", 0.2)
            put("max_tokens", 1_600)
            put("stream", false)
        }.toString()

        try {
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val reason = connection.responseMessage ?: "HTTP $code"
                error("FreeLLMAPI $code: ${text.take(300).ifBlank { reason }}")
            }

            val content = JSONObject(text)
                .optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                .orEmpty()
                .trim()
            if (content.isBlank()) error("FreeLLMAPI вернул пустой ответ")
            content
        } finally {
            connection.disconnect()
        }
    }

    private fun endpoint(raw: String): String {
        val base = raw.trim().trimEnd('/')
        return when {
            base.endsWith("/chat/completions") -> base
            base.endsWith("/v1") -> "$base/chat/completions"
            else -> "$base/v1/chat/completions"
        }
    }

    /** Превращает ChatML-промпт в messages для OpenAI-совместимого API. */
    private fun messagesFromPrompt(prompt: String): JSONArray {
        val messages = JSONArray()
        val block = Regex("<\\|im_start\\|>(.*?)<\\|im_end\\|>", RegexOption.DOT_MATCHES_ALL)
        for (match in block.findAll(prompt)) {
            val raw = match.groupValues[1]
            val role = raw.substringBefore('\n').trim()
            val content = raw.substringAfter('\n', "").trim()
            if (role in setOf("system", "user", "assistant") && content.isNotEmpty()) {
                messages.put(JSONObject().put("role", role).put("content", content))
            }
        }
        if (messages.length() == 0) {
            messages.put(
                JSONObject().put("role", "user").put(
                    "content",
                    prompt.replace(Regex("<\\|[^>]+\\|>"), " ")
                        .replace(Regex("\\s+"), " ")
                        .trim()
                )
            )
        }
        return messages
    }
}
