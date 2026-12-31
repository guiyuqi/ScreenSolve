package com.fragranstea.screensolve.data

import android.content.Context
import android.util.Log
import com.fragranstea.screensolve.data.SettingsStore.Channel
import com.fragranstea.screensolve.recognize.Answer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 一轮追问。
 *
 * [answer] 存**展示用文本**（可能是一段 markdown）：从历史里继续聊的时候要把它回放给模型，
 * 展示文本足够表达上下文，没必要为了这一点把原始 JSON 也存下来。
 */
data class HistoryTurn(
    val question: String,
    val answer: String,
    val createdAt: Long,
)

/** 一条历史记录。保存了预览图不代表允许将它用于追问。 */
data class HistoryEntry(
    val id: Long,
    val createdAt: Long,
    val subject: String,
    val question: String,
    val answer: String,
    val steps: List<String>,
    val conclusion: String,
    val knowledgePoints: List<String>,
    val confidence: Double,
    val imageFileName: String?,
    /** 旧索引没有通道，未知来源一律按纯文字处理。 */
    val channel: Channel?,
    /** 首轮实际发给模型的 OCR 原文，模型回显的 question 可能被改写或为空。 */
    val ocrText: String?,
    /** M5：这张卡片的追问历史（首轮问答在其它字段里，这里只存追问） */
    val turns: List<HistoryTurn> = emptyList(),
) {
    fun maySendImage(current: Channel): Boolean =
        channel == Channel.VISION && current == Channel.VISION && ocrText == null

    fun toContextText(): String = buildString {
        val title = question.ifBlank { ocrText.orEmpty() }
        if (title.isNotBlank()) appendLine("题目：$title")
        appendLine("答案：$answer")
        if (steps.isNotEmpty()) {
            appendLine("解析：")
            steps.forEachIndexed { index, step -> appendLine("${index + 1}. $step") }
        }
        if (conclusion.isNotBlank()) appendLine(conclusion)
    }.trim()
}

/**
 * 历史记录：只保留最近 [MAX_ENTRIES] 条，题目图存在应用私有目录。
 *
 * 为什么连图片一起存：用户回来复查时，"当时框的是哪道题"是最关键的信息，
 * 预览图保存在 `filesDir/history/`。追问是否附图由 [HistoryEntry.maySendImage] 决定。
 */
class HistoryStore internal constructor(private val dir: File) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, DIR_NAME))

    private val indexFile = File(dir, INDEX_FILE)

    init {
        if (!dir.exists()) dir.mkdirs()
    }

    /** 保存一次成功的识题；[jpeg] 为空则不存图。 */
    fun save(jpeg: ByteArray?, answer: Answer, channel: Channel, ocrText: String?): HistoryEntry? =
        synchronized(lock) {
            var image: File? = null
            try {
                val entries = loadEntries()
                val now = System.currentTimeMillis()
                val id = maxOf(now, (entries.maxOfOrNull { it.id } ?: 0L) + 1)
                if (jpeg != null && jpeg.isNotEmpty()) {
                    image = File(dir, "$id.jpg")
                    image.writeBytes(jpeg)
                }
                val entry = HistoryEntry(
                    id = id,
                    createdAt = now,
                    subject = answer.subject,
                    question = answer.question,
                    answer = answer.answer,
                    steps = answer.steps,
                    conclusion = answer.conclusion,
                    knowledgePoints = answer.knowledgePoints,
                    confidence = answer.confidence,
                    imageFileName = image?.name,
                    channel = channel,
                    ocrText = ocrText,
                )
                writeIndex(listOf(entry) + entries.take(MAX_ENTRIES - 1))
                // 新索引成功落盘后再删除已淘汰的图片。
                entries.drop(MAX_ENTRIES - 1).forEach { old -> runCatching { imageFile(old)?.delete() } }
                entry
            } catch (e: Exception) {
                image?.delete()
                Log.w(TAG, "保存历史失败：${e.javaClass.simpleName}")
                null
            }
        }

    fun appendTurn(entryId: Long, question: String, answer: String): HistoryEntry? = synchronized(lock) {
        try {
            val entries = loadEntries().toMutableList()
            val index = entries.indexOfFirst { it.id == entryId }
            if (index < 0) return null
            val updated = entries[index].copy(
                turns = entries[index].turns + HistoryTurn(question, answer, System.currentTimeMillis()),
            )
            entries[index] = updated
            writeIndex(entries)
            updated
        } catch (e: Exception) {
            Log.w(TAG, "追加追问失败：${e.javaClass.simpleName}")
            null
        }
    }

    fun entry(id: Long): HistoryEntry? = entries().firstOrNull { it.id == id }

    /** 最近的历史，新的在前。读取失败时不允许后续写入覆盖原有索引。 */
    fun entries(): List<HistoryEntry> = synchronized(lock) {
        try {
            loadEntries()
        } catch (e: Exception) {
            Log.w(TAG, "读取历史失败：${e.javaClass.simpleName}")
            emptyList()
        }
    }

    fun imageFile(entry: HistoryEntry): File? {
        val name = entry.imageFileName ?: return null
        return File(dir, name).takeIf { it.isFile }
    }

    fun clear() = synchronized(lock) {
        // 索引损坏或进程在写入时中断，清空时也要移除残留的题目图。
        dir.listFiles()?.filter { it.extension == "jpg" || it == indexFile || it == tempFile }
            ?.forEach { it.delete() }
    }

    private fun loadEntries(): List<HistoryEntry> {
        if (!indexFile.exists()) return emptyList()
        val array = JSONArray(indexFile.readText())
        return (0 until array.length()).map { parse(array.getJSONObject(it)) }
    }

    private val tempFile = File(dir, "$INDEX_FILE.tmp")

    private fun writeIndex(entries: List<HistoryEntry>) {
        val array = JSONArray()
        entries.forEach { array.put(toJson(it)) }
        tempFile.writeText(array.toString())
        Files.move(tempFile.toPath(), indexFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun parse(obj: JSONObject): HistoryEntry = HistoryEntry(
        id = obj.optLong("id"),
        createdAt = obj.optLong("createdAt"),
        subject = obj.optString("subject"),
        question = obj.optString("question"),
        answer = obj.optString("answer"),
        steps = obj.optJSONArray("steps").toStringList(),
        conclusion = obj.optString("conclusion"),
        knowledgePoints = obj.optJSONArray("knowledgePoints").toStringList(),
        confidence = obj.optDouble("confidence", 0.0),
        imageFileName = obj.optString("imageFileName").takeIf { it.isNotBlank() },
        channel = Channel.entries.find { it.name == obj.opt("channel") },
        ocrText = (obj.opt("ocrText") as? String)?.takeIf { it.isNotBlank() },
        turns = obj.optJSONArray("turns").toTurns(),
    )

    private fun toJson(entry: HistoryEntry): JSONObject = JSONObject().apply {
        put("id", entry.id)
        put("createdAt", entry.createdAt)
        put("subject", entry.subject)
        put("question", entry.question)
        put("answer", entry.answer)
        put("steps", JSONArray(entry.steps))
        put("conclusion", entry.conclusion)
        put("knowledgePoints", JSONArray(entry.knowledgePoints))
        put("confidence", entry.confidence)
        put("imageFileName", entry.imageFileName.orEmpty())
        put("channel", entry.channel?.name)
        put("ocrText", entry.ocrText)
        put("turns", JSONArray().apply {
            entry.turns.forEach { turn ->
                put(JSONObject().apply {
                    put("question", turn.question)
                    put("answer", turn.answer)
                    put("createdAt", turn.createdAt)
                })
            }
        })
    }

    private fun JSONArray?.toTurns(): List<HistoryTurn> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { index ->
            val obj = optJSONObject(index) ?: return@mapNotNull null
            HistoryTurn(
                question = obj.optString("question"),
                answer = obj.optString("answer"),
                createdAt = obj.optLong("createdAt"),
            )
        }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { optString(it).takeIf { s -> s.isNotBlank() } }
    }

    companion object {
        // 悬浮窗和历史页各自持有一个实例，读改写必须共用同一把锁。
        private val lock = Any()
        const val MAX_ENTRIES = 10
        private const val TAG = "HistoryStore"
        private const val DIR_NAME = "history"
        private const val INDEX_FILE = "index.json"
    }
}
