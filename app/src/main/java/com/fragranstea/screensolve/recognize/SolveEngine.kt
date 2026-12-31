package com.fragranstea.screensolve.recognize

import android.util.Log
import com.fragranstea.screensolve.data.SecureKeyStore
import com.fragranstea.screensolve.data.SettingsStore
import com.fragranstea.screensolve.network.DeepSeekClient
import org.json.JSONObject

/**
 * 识题编排：读设置 → 读 Key → 拼消息 → 调接口（流式）→ 解析结果。
 *
 * 首轮和追问都从 [SolveSession] 生成请求，只有请求成功后才提交会话。
 * 阻塞执行，必须放在工作线程。
 */
class SolveEngine(
    private val settings: SettingsStore,
    private val keyStore: SecureKeyStore,
    private val client: DeepSeekClient = DeepSeekClient(),
) {

    fun ask(
        session: SolveSession,
        followUp: String? = null,
        onReasoning: (String) -> Unit = {},
    ): SolveOutcome {
        val apiKey = keyStore.load()
        if (apiKey.isNullOrBlank()) return SolveOutcome.Failure(SolveError.NO_API_KEY)
        if (apiKey.any { it !in '!'..'~' }) return SolveOutcome.Failure(SolveError.INVALID_KEY)

        val current = settings.channel
        if (followUp == null && session.hasImage && current != SettingsStore.Channel.VISION) {
            return SolveOutcome.Failure(SolveError.CHANNEL_CHANGED)
        }
        val thinking = settings.deepThinking
        val body = JSONObject().apply {
            put("model", settings.modelName)
            put("messages", session.messagesFor(current, followUp))
            put("response_format", JSONObject().apply { put("type", "json_object") })
            put("thinking", JSONObject().apply { put("type", if (thinking) "enabled" else "disabled") })
            put("stream", true)
        }

        // 开思考模式会明显更慢，读超时要放宽
        val readTimeout = if (thinking) THINKING_TIMEOUT_MS else NORMAL_TIMEOUT_MS

        return try {
            val content = client.chatCompletionStream(
                apiKey = apiKey,
                body = body,
                readTimeoutMs = readTimeout,
                onReasoning = onReasoning,
            )
            val answer = AnswerParser.parse(content)
            session.recordAnswer(followUp, answer)
            SolveOutcome.Success(answer)
        } catch (e: DeepSeekClient.ApiException) {
            Log.w(TAG, "识题失败: ${e.error}")
            SolveOutcome.Failure(e.error, e.message)
        } catch (e: Exception) {
            Log.e(TAG, "识题异常：${e.javaClass.simpleName}")
            SolveOutcome.Failure(SolveError.UNKNOWN)
        }
    }

    private companion object {
        const val TAG = "SolveEngine"
        const val NORMAL_TIMEOUT_MS = 90_000
        const val THINKING_TIMEOUT_MS = 180_000
    }
}
