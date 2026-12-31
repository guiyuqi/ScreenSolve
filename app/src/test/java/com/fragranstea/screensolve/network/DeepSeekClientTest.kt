package com.fragranstea.screensolve.network

import com.fragranstea.screensolve.recognize.SolveError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class DeepSeekClientTest {
    private val client = DeepSeekClient()

    @Test
    fun streamCombinesContentAndIgnoresJsonNullAndKeepAlives() {
        val reasoning = mutableListOf<String>()
        val stream = """
            : keep-alive

            data: {"choices":[{"delta":{"role":"assistant","reasoning_content":"先","content":null},"finish_reason":null}]}
            data: {"choices":[{"delta":{"reasoning_content":"算","content":"结果是 "}}]}
            data: {"choices":[{"delta":{"reasoning_content":null,"content":"null"}}]}
            data: {"choices":[{"delta":{},"finish_reason":"stop"}]}
            data: {"choices":[],"usage":{"total_tokens":50}}
            data: [DONE]
        """.trimIndent()

        val answer = client.readStream(stream.reader().buffered(), onReasoning = { reasoning.add(it) })

        assertEquals("结果是 null", answer)
        assertEquals(listOf("先", "先算"), reasoning)
    }

    @Test
    fun acceptsEitherDoneOrStopIncludingFinalContent() {
        assertEquals("答案", read(answer + "data: [DONE]"))
        assertEquals("答案", read("""data: {"choices":[{"delta":{"content":"答案"},"finish_reason":"stop"}]}"""))
    }

    @Test
    fun refusesPartialAnswersAndDoesNotExposePayload() {
        val endings = listOf(
            "",
            "data: 私密内容",
            "event: error",
            """data: {"error":{"message":"私密内容"}}""",
            """data: {"choices":[{"delta":{"content":42}}]}""",
            """data: {"choices":[{"delta":{},"finish_reason":"length"}]}""",
            """data: {"choices":[{"delta":{},"finish_reason":"content_filter"}]}""",
        )
        for (ending in endings) {
            val stream = if (ending.isEmpty()) answer else answer + ending + "\n\ndata: [DONE]"
            val error = assertThrows(DeepSeekClient.ApiException::class.java) { read(stream) }
            assertEquals(SolveError.BAD_RESPONSE, error.error)
            assertFalse(error.message.orEmpty().contains("私密内容"))
        }
    }

    @Test
    fun emptyCompletedStreamReportsEmptyResponse() {
        val error = assertThrows(DeepSeekClient.ApiException::class.java) { read("data: [DONE]") }
        assertEquals(SolveError.EMPTY_RESPONSE, error.error)
    }

    private val answer = """data: {"choices":[{"delta":{"content":"答案"}}]}""" + "\n\n"

    private fun read(stream: String) = client.readStream(stream.reader().buffered())
}
