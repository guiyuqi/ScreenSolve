package com.fragranstea.screensolve.recognize

import com.fragranstea.screensolve.data.HistoryEntry
import com.fragranstea.screensolve.data.HistoryStore
import com.fragranstea.screensolve.data.SettingsStore.Channel
import com.fragranstea.screensolve.data.SettingsStore.Channel.OCR
import com.fragranstea.screensolve.data.SettingsStore.Channel.VISION
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SolveSessionTest {
    @get:Rule val folder = TemporaryFolder()
    private val store get() = HistoryStore(folder.root) // 模拟悬浮窗写入、历史页用另一实例打开
    private val jpeg = byteArrayOf(1, 2, 3)
    private val first = AnswerParser.parse("""{"question":"模型回显","answer":"首轮答案"}""")
    private val original = "OCR 原文\nA. 甲  B. 乙"

    @Test
    fun ocrNeverReadsPreviewEvenAfterSwitchingToVision() {
        assertTextOnly(SolveSession.text("", original).messagesFor(OCR), original)
        for (preview in listOf(jpeg, null)) {
            val entry = save(OCR, preview)
            assertEquals(preview != null, store.imageFile(entry) != null)
            assertEquals(OCR, entry.channel)
            for (current in listOf(OCR, VISION)) {
                val session = restoreWithoutImageRead(entry, current)
                assertTextOnly(session.messagesFor(current, "为什么"), original)
            }
        }
    }

    @Test
    fun missingOrUnknownChannelDefaultsToTextEvenWithPreview() {
        val id = save(VISION).id
        val index = folder.root.resolve("index.json")
        val entries = JSONArray(index.readText())
        val row = entries.getJSONObject(0)
        for (channel in listOf(null, "UNKNOWN")) {
            if (channel == null) row.remove("channel") else row.put("channel", channel)
            index.writeText(entries.toString())
            val entry = checkNotNull(store.entry(id))
            val session = restoreWithoutImageRead(entry, VISION)
            assertTextOnly(session.messagesFor(VISION, "继续"), first.question)
        }
    }

    @Test
    fun legacyPlainTextAnswerCanContinueWithoutAStoredQuestion() {
        val entry = save(VISION).copy(channel = null, question = "")
        val restored = restoreWithoutImageRead(entry, VISION)
        val messages = restored.messagesFor(VISION, "解释一下")
        assertTextOnly(messages, PromptBuilder.userInstructionForText(""))
        assertTrue(messages.getJSONObject(2).getString("content").contains(entry.answer))
        assertTrue(messages.userText(3).startsWith("解释一下"))
    }

    @Test
    fun missingAnswerFieldsAndOcrTextDoNotProduceLiteralNulls() {
        val answer = AnswerParser.parse("""{"question":null,"answer":42,"steps":[null,"计算"],"confidence":2}""")
        assertEquals("", answer.question)
        assertEquals("42", answer.answer)
        assertEquals(listOf("计算"), answer.steps)
        assertEquals(1.0, answer.confidence, 0.0)
        val entry = save(OCR).copy(ocrText = null)
        val restored = restoreWithoutImageRead(entry, VISION)
        assertTextOnly(restored.messagesFor(VISION, "解释一下"), first.question)
    }

    @Test
    fun visionRequiresBothAnAvailableImageAndCurrentPermission() {
        val entry = save(VISION)
        val conflict = restoreWithoutImageRead(entry.copy(ocrText = original), VISION)
        assertTextOnly(conflict.messagesFor(VISION, "继续"), original)
        fun reopen() = SolveSession.restore(entry, "", VISION) { store.imageFile(entry)?.readBytes() }
        val session = reopen()
        val content = session.messagesFor(VISION, "继续").getJSONObject(1).getJSONArray("content")
        val image = content.getJSONObject(1)
        assertEquals("image_url", image.getString("type"))
        assertEquals("data:image/jpeg;base64,AQID", image.getJSONObject("image_url").getString("url"))

        assertTextOnly(session.messagesFor(OCR, "继续"), first.question)
        assertTextOnly(restoreWithoutImageRead(entry, OCR).messagesFor(OCR, "继续"), first.question)
        assertTrue(checkNotNull(store.imageFile(entry)).delete())
        assertTextOnly(reopen().messagesFor(VISION, "继续"), first.question)
    }

    @Test
    fun failedQuestionDoesNotEnterTheNextRequest() {
        val session = SolveSession.vision("", jpeg)
        session.recordAnswer(null, first)
        val failed = session.messagesFor(OCR, "失败的追问")
        assertTextOnly(failed, first.question)
        assertTrue(failed.userText(3).startsWith("失败的追问"))
        val retry = session.messagesFor(OCR, "换个问法")
        assertEquals(4, retry.length())
        assertFalse(retry.toString().contains("失败的追问"))
        assertTrue(retry.userText(3).startsWith("换个问法"))
    }

    @Test
    fun liveAndRestoredSessionsKeepFirstAnswerAndFiveCompletePairs() {
        val live = SolveSession.text("", original)
        live.recordAnswer(null, first)
        val id = save(OCR).id
        for (i in 1..7) {
            live.recordAnswer("问$i", AnswerParser.parse("答$i"))
            checkNotNull(store.appendTurn(id, "问$i", "答$i"))
        }
        val restored = restoreWithoutImageRead(checkNotNull(store.entry(id)), VISION)
        for (session in listOf(live, restored)) {
            val messages = session.messagesFor(VISION, "下一问")
            assertTextOnly(messages, original)
            assertEquals(14, messages.length())
            assertTrue(messages.getJSONObject(2).getString("content").contains(first.answer))
            for (i in 3..7) {
                val offset = 3 + (i - 3) * 2
                assertEquals("问$i", messages.userText(offset))
                val reply = messages.getJSONObject(offset + 1)
                assertEquals("assistant", reply.getString("role"))
                assertEquals("答$i", reply.getString("content"))
            }
            assertTrue(messages.userText(13).startsWith("下一问"))
        }
    }

    @Test
    fun concurrentAppendsAcrossStoresDoNotLoseTurns() {
        val id = save(OCR).id
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val pairs = (1..16).map { "问$it" to "答$it" }
        try {
            val tasks = pairs.map { (question, answer) ->
                pool.submit {
                    start.await()
                    checkNotNull(store.appendTurn(id, question, answer))
                }
            }
            start.countDown()
            tasks.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        val saved = checkNotNull(store.entry(id))
        assertEquals(pairs.size, saved.turns.size)
        assertEquals(pairs.toSet(), saved.turns.map { it.question to it.answer }.toSet())
        assertTextOnly(restoreWithoutImageRead(saved, VISION).messagesFor(VISION, "继续"), original)
    }

    @Test
    fun keepsOnlyTenNewestEntriesAndTheirImages() {
        val newest = List(12) { save(VISION) }.takeLast(10).reversed()
        assertEquals(newest.map { it.id }, store.entries().map { it.id })
        val images = folder.root.listFiles().orEmpty().filter { it.extension == "jpg" }
        assertEquals(newest.map { it.imageFileName }.toSet(), images.map { it.name }.toSet())
    }

    private fun save(channel: Channel, image: ByteArray? = jpeg): HistoryEntry {
        val saved = checkNotNull(store.save(image, first, channel, original.takeIf { channel == OCR }))
        return checkNotNull(store.entry(saved.id))
    }

    private fun restoreWithoutImageRead(entry: HistoryEntry, current: Channel) =
        SolveSession.restore(entry, "", current) { error("纯文字追问不应读取本地预览图") }

    private fun assertTextOnly(messages: JSONArray, question: String) {
        assertFalse(messages.toString().contains("image_url"))
        assertFalse(messages.toString().contains("data:image"))
        assertTrue(messages.userText(1).contains(question))
    }

    private fun JSONArray.userText(index: Int): String {
        val user = getJSONObject(index)
        assertEquals("user", user.getString("role"))
        return user.getJSONArray("content").getJSONObject(0).getString("text")
    }
}
