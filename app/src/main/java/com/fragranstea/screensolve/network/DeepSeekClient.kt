package com.fragranstea.screensolve.network

import com.fragranstea.screensolve.recognize.SolveError
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/**
 * DeepSeek Chat Completions 的最小客户端。
 *
 * 使用 [HttpURLConnection]，逐行读取流式响应。
 */
class DeepSeekClient {

    class ApiException(val error: SolveError, message: String) : Exception(message)

    /**
     * 发送流式请求（SSE），返回拼好的 `content` 全文。
     *
     * 设计取舍：我们仍然要求模型输出 JSON，所以**流式内容对用户没意义**（会是一堆
     * `{"answer":"\frac...` 的碎片）。因此：
     * - `reasoning_content` 的增量交给 [onReasoning]，用于显示"正在思考"的实时文本
     * - `content` 只累加、不外显，收完后一次性交给解析层渲染成公式
     *
     * 阻塞调用，**必须在工作线程执行**。
     */
    fun chatCompletionStream(
        apiKey: String,
        body: JSONObject,
        readTimeoutMs: Int,
        onReasoning: (String) -> Unit = {},
        onContent: ((String) -> Unit)? = null,
    ): String {
        val connection = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "text/event-stream")
            setRequestProperty("Authorization", "Bearer $apiKey")
        }

        val payload = body.toString().toByteArray(Charsets.UTF_8)
        try {
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }

            val status = connection.responseCode
            if (status !in 200..299) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }
                throw ApiException(mapStatus(status), extractMessage(detail) ?: "HTTP $status")
            }

            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                readStream(reader, onReasoning, onContent)
            }
        } catch (e: SocketTimeoutException) {
            throw ApiException(SolveError.TIMEOUT, e.message ?: "读取超时")
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            throw ApiException(SolveError.NETWORK, e.message ?: "网络错误")
        } finally {
            connection.disconnect()
        }
    }

    /** 只有正常结束的流才能进入答案解析和历史记录，避免把断流后的半截 JSON 当成正文。 */
    internal fun readStream(
        reader: BufferedReader,
        onReasoning: (String) -> Unit = {},
        onContent: ((String) -> Unit)? = null,
    ): String {
        val content = StringBuilder()
        val reasoning = StringBuilder()
        var completed = false
        while (true) {
            val line = reader.readLine() ?: break
            if (line.startsWith("event:") && line.substringAfter(':').trim() == "error") {
                throw ApiException(SolveError.BAD_RESPONSE, "服务端返回流式错误")
            }
            if (!line.startsWith("data:")) continue // 空行、心跳等
            val payload = line.removePrefix("data:").trim()
            if (payload.isEmpty()) continue
            if (payload == "[DONE]") {
                completed = true
                break
            }

            val chunk = parseObject(payload)
            if (!chunk.isNull("error")) throw ApiException(SolveError.BAD_RESPONSE, "服务端返回流式错误")
            val choices = chunk.optJSONArray("choices")
                ?: throw ApiException(SolveError.BAD_RESPONSE, "缺少 choices")
            if (choices.length() == 0) continue // 仅含用量统计的分片
            if (completed) throw ApiException(SolveError.BAD_RESPONSE, "回答结束后收到多余分片")
            val choice = choices.optJSONObject(0)
                ?: throw ApiException(SolveError.BAD_RESPONSE, "响应分片格式错误")
            if (!choice.isNull("finish_reason")) {
                if (choice.optString("finish_reason") != "stop") {
                    throw ApiException(SolveError.BAD_RESPONSE, "模型未能完整生成回答")
                }
                completed = true
            }
            if (completed && choice.isNull("delta")) continue
            val delta = choice.optJSONObject("delta")
                ?: throw ApiException(SolveError.BAD_RESPONSE, "缺少 delta")
            delta.optionalText("reasoning_content")?.let {
                reasoning.append(it)
                onReasoning(reasoning.toString())
            }
            delta.optionalText("content")?.let {
                content.append(it)
                onContent?.invoke(content.toString())
            }
        }
        if (!completed) throw ApiException(SolveError.BAD_RESPONSE, "回答传输中断，请重试")
        if (content.isBlank()) throw ApiException(SolveError.EMPTY_RESPONSE, "流式响应没有 content")
        return content.toString()
    }

    // Android 的 optString 会把 JSON null 变成 "null"。真正的字符串 "null" 则需要原样保留。
    private fun JSONObject.optionalText(key: String): String? {
        if (isNull(key)) return null
        val text = opt(key) as? String ?: throw ApiException(SolveError.BAD_RESPONSE, "响应内容格式错误")
        return text.ifEmpty { null }
    }

    private fun parseObject(text: String): JSONObject = try {
        JSONObject(text)
    } catch (_: JSONException) {
        // JSONException 的消息可能包含完整响应，不能直接记录或展示。
        throw ApiException(SolveError.BAD_RESPONSE, "响应不是 JSON")
    }

    private fun extractMessage(errorBody: String?): String? = try {
        errorBody?.let { JSONObject(it).optJSONObject("error")?.optString("message") }
    } catch (t: Throwable) {
        null
    }

    private fun mapStatus(status: Int): SolveError = when (status) {
        401, 403 -> SolveError.INVALID_KEY
        402 -> SolveError.NO_BALANCE
        413 -> SolveError.REQUEST_TOO_LARGE
        429 -> SolveError.RATE_LIMIT
        else -> SolveError.UNKNOWN
    }

    private companion object {
        const val ENDPOINT = "https://api.deepseek.com/chat/completions"
        const val CONNECT_TIMEOUT_MS = 15_000
    }
}
