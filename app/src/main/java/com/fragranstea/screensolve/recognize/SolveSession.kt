package com.fragranstea.screensolve.recognize

import com.fragranstea.screensolve.capture.ImagePipeline
import com.fragranstea.screensolve.data.HistoryEntry
import com.fragranstea.screensolve.data.SettingsStore.Channel
import org.json.JSONArray
import org.json.JSONObject

/** 每道题单独持有上下文。只有视觉会话可以持有图片，文字会话从不接收预览图。 */
class SolveSession private constructor(
    private val style: String,
    private val imageUrl: String?,
    private var questionText: String,
) {
    val hasImage: Boolean get() = imageUrl != null
    private var firstAnswer: String? = null
    private val turns = ArrayDeque<Pair<String, String>>()

    /** 每次发送前检查当前设置，切到 OCR 后已打开的视觉卡片也不再发图。 */
    fun messagesFor(current: Channel, followUp: String? = null): JSONArray {
        val image = imageUrl?.takeIf { current == Channel.VISION }
        val system = if (image == null) PromptBuilder.systemPromptForText(style) else PromptBuilder.systemPrompt(style)
        val firstUser = if (image == null) {
            textContent(PromptBuilder.userInstructionForText(questionText))
        } else {
            textContent(PromptBuilder.userInstruction()).put(JSONObject().apply {
                put("type", "image_url")
                put("image_url", JSONObject().put("url", image))
            })
        }

        return JSONArray().apply {
            put(message("system", system))
            put(message("user", firstUser))
            firstAnswer?.let { put(message("assistant", it)) }
            for ((question, answer) in turns) {
                put(message("user", textContent(question)))
                put(message("assistant", answer))
            }
            // 本次提问只放到请求快照里。失败或重试都不会污染下一次请求。
            if (followUp != null) {
                put(message("user", textContent(followUp + PromptBuilder.followUpInstruction())))
            }
        }
    }

    /** 只提交成功的一轮。保留首轮和最近五对完整问答，避免出现孤立的回答。 */
    fun recordAnswer(followUp: String?, answer: Answer) {
        if (followUp == null) {
            firstAnswer = answer.raw
            if (questionText.isBlank()) questionText = answer.question
        } else {
            turns.addLast(followUp to answer.raw)
            if (turns.size > MAX_FOLLOW_UP_TURNS) turns.removeFirst()
        }
    }

    private fun message(role: String, content: Any) = JSONObject().put("role", role).put("content", content)

    private fun textContent(text: String) =
        JSONArray().put(JSONObject().put("type", "text").put("text", text))

    companion object {
        private const val MAX_FOLLOW_UP_TURNS = 5

        fun vision(style: String, jpeg: ByteArray) = SolveSession(style, ImagePipeline.toDataUrl(jpeg), "")

        fun text(style: String, ocrText: String) = SolveSession(style, null, ocrText)

        /** 旧记录没有可信的通道标记，不能根据有没有缩略图来推断。 */
        fun restore(
            entry: HistoryEntry,
            style: String,
            current: Channel,
            readImage: () -> ByteArray?,
        ): SolveSession {
            val jpeg = if (entry.maySendImage(current)) readImage() else null
            val image = jpeg?.takeIf { it.isNotEmpty() }?.let(ImagePipeline::toDataUrl)
            return SolveSession(style, image, entry.ocrText ?: entry.question).apply {
                firstAnswer = entry.toContextText()
                entry.turns.takeLast(MAX_FOLLOW_UP_TURNS).forEach { turns.addLast(it.question to it.answer) }
            }
        }
    }
}
