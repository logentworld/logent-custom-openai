package com.sleepysoong.logent.customopenai

import com.sleepysoong.logent.plugin.ApiMessage
import com.sleepysoong.logent.plugin.PluginAiException
import com.sleepysoong.logent.plugin.PluginAiProvider
import com.sleepysoong.logent.plugin.PluginAiRequest
import com.sleepysoong.logent.plugin.PluginAiStreamEvent
import com.sleepysoong.logent.plugin.PluginHost
import com.sleepysoong.logent.plugin.PluginHttpRequest
import com.sleepysoong.logent.plugin.PluginHttpResponse
import com.sleepysoong.logent.plugin.PluginSettingEntry
import com.sleepysoong.logent.plugin.ProcessResult
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamAndProfileRegressionTest {
    @Test
    fun `ResponsesStream은 공백만 있는 본문·사고·도구 인자 델타를 버리지 않아요`() {
        val events = mutableListOf<PluginAiStreamEvent>()
        val stream = ResponsesStream(events::add)
        feedSse(
            stream::accept,
            """{"type":"response.reasoning_summary_text.delta","delta":"step"}""",
            """{"type":"response.reasoning_summary_text.delta","delta":" "}""",
            """{"type":"response.reasoning_summary_text.delta","delta":"1"}""",
            """{"type":"response.output_text.delta","delta":"if (ok) {"}""",
            """{"type":"response.output_text.delta","delta":"\n"}""",
            """{"type":"response.output_text.delta","delta":"    "}""",
            """{"type":"response.output_text.delta","delta":"run()"}""",
            """{"type":"response.output_text.delta","delta":" "}""",
            """{"type":"response.output_text.delta","delta":"}"}""",
            """{"type":"response.output_item.added","item":{"type":"function_call","id":"item-1","call_id":"call-1","name":"write","arguments":""}}""",
            """{"type":"response.function_call_arguments.delta","item_id":"item-1","delta":"{\"code\":\"a"}""",
            """{"type":"response.function_call_arguments.delta","item_id":"item-1","delta":" "}""",
            """{"type":"response.function_call_arguments.delta","item_id":"item-1","delta":"\\n"}""",
            """{"type":"response.function_call_arguments.delta","item_id":"item-1","delta":"    "}""",
            """{"type":"response.function_call_arguments.delta","item_id":"item-1","delta":"b\"}"}""",
            """{"type":"response.completed","response":{"model":"codex-model"}}""",
        )

        val result = stream.finish()
        assertEquals(
            listOf(
                PluginAiStreamEvent.Reasoning("step"),
                PluginAiStreamEvent.Reasoning(" "),
                PluginAiStreamEvent.Reasoning("1"),
                PluginAiStreamEvent.Content("if (ok) {"),
                PluginAiStreamEvent.Content("\n"),
                PluginAiStreamEvent.Content("    "),
                PluginAiStreamEvent.Content("run()"),
                PluginAiStreamEvent.Content(" "),
                PluginAiStreamEvent.Content("}"),
            ),
            events,
        )
        assertEquals("if (ok) {\n    run() }", (result.message.content as JsonPrimitive).content)
        assertEquals("""{"code":"a \n    b"}""", result.message.toolCalls!!.single().function.arguments)
        assertEquals("codex-model", result.responseModel)
    }

    @Test
    fun `ChatCompletionsStream은 빈 id·finish_reason·model 청크로 유효한 값을 덮어쓰지 않아요`() {
        val events = mutableListOf<PluginAiStreamEvent>()
        val stream = ChatCompletionsStream(events::add)
        feedSse(
            stream::accept,
            """{"model":"served-model","choices":[{"delta":{"content":"답변"},"finish_reason":""}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_real","function":{"name":"read","arguments":"{\"path\":"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"","function":{"arguments":"\"a.kt\"}"}}]},"finish_reason":"tool_calls"}]}""",
            """{"model":"","choices":[],"usage":{"prompt_tokens":11,"completion_tokens":4}}""",
            "[DONE]",
        )

        val result = stream.finish()
        assertEquals("답변", (result.message.content as JsonPrimitive).content)
        val call = result.message.toolCalls!!.single()
        assertEquals("call_real", call.id)
        assertEquals("read", call.function.name)
        assertEquals("""{"path":"a.kt"}""", call.function.arguments)
        assertEquals("served-model", result.responseModel)
        assertEquals(11, result.inputTokens)
        assertEquals(4, result.outputTokens)
    }

    @Test
    fun `ChatCompletionsStream은 빈 finish_reason만 받고 끊긴 스트림을 완료로 보지 않아요`() {
        val stream = ChatCompletionsStream {}
        feedSse(
            stream::accept,
            """{"model":"served-model","choices":[{"delta":{"content":"미완료"},"finish_reason":""}]}""",
        )

        val failure = runCatching { stream.finish() }.exceptionOrNull()
        assertTrue(failure is PluginAiException)
    }

    @Test
    fun `ChatCompletionsStream은 빈 이름 도구를 걸러내고 빈 id에는 기본 id를 부여해요`() {
        val stream = ChatCompletionsStream {}
        feedSse(
            stream::accept,
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"","function":{"name":"   ","arguments":"{}"}},{"index":2,"id":"  ","function":{"name":"grep","arguments":"{\"q\":\"ok\"}"}}]}}]}""",
            "[DONE]",
        )

        val result = stream.finish()
        val call = result.message.toolCalls!!.single()
        assertEquals("call_2", call.id)
        assertEquals("grep", call.function.name)
        assertEquals("""{"q":"ok"}""", call.function.arguments)

        val emptyToolStream = ChatCompletionsStream {}
        feedSse(
            emptyToolStream::accept,
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"","function":{"name":" ","arguments":"{}"}}]}}]}""",
            "[DONE]",
        )
        assertTrue(runCatching { emptyToolStream.finish() }.exceptionOrNull() is PluginAiException)
    }

    @Test
    fun `비스트리밍 응답의 빈 model 문자열은 null로 처리해요`() = runBlocking {
        val host = StaticResponseHost(
            entry = PluginSettingEntry(
                "plain",
                mapOf(
                    "name" to "기본",
                    "type" to OPENAI_TYPE,
                    "endpoint" to "https://chat.example/v1",
                    "model" to "gpt-4.1-mini",
                ),
            ),
            body = """{"model":"","choices":[{"message":{"role":"assistant","content":"완료"}}]}""",
        )
        val provider = CustomOpenAiPlugin().services(host).filterIsInstance<PluginAiProvider>().single()
        val result = provider.open(host).complete(
            PluginAiRequest("", listOf(ApiMessage("user", JsonPrimitive("질문")))),
        )
        assertNull(result.responseModel)
        assertEquals("완료", (result.message.content as JsonPrimitive).content)
    }

    @Test
    fun `ProviderProfile은 앞뒤 공백을 제거한 뒤 이름을 80자로 제한해요`() {
        val raw = "  " + "가".repeat(95) + "  "
        val entry = PluginSettingEntry("long-name", mapOf("name" to raw))
        val profile = ProviderProfile(entry)
        assertEquals(80, profile.name.length)
        assertEquals("가".repeat(80), profile.name)

        val host = StaticResponseHost(entry, """{"choices":[{"message":{"role":"assistant","content":"ok"}}]}""")
        val provider = CustomOpenAiPlugin().services(host).filterIsInstance<PluginAiProvider>().single()
        assertEquals("가".repeat(80), provider.name)

        val blankProfile = ProviderProfile(PluginSettingEntry("blank", mapOf("name" to "   ")))
        assertEquals("AI 제공자", blankProfile.name)
    }

    @Test
    fun `OpenCodeGo는 정각 남은 시간에서 0분을 생략하고 상태 문자열을 정제해요`() {
        val now = Instant.parse("2026-11-14T10:00:00Z")
        val longStatus = "  rate\r\nlimited\u0000\t" + "x".repeat(50)
        val usage = OpenCodeGo.Usage(
            listOf(
                OpenCodeGo.Window("5시간", 98.0, "ok", now.plusSeconds(2 * 3600)),
                OpenCodeGo.Window("주간", 70.0, "ok", now.plusSeconds(2 * 3600 + 21 * 60)),
                OpenCodeGo.Window("월간", 0.0, longStatus, null),
            ),
        )
        val formatted = OpenCodeGo.formatUsage(usage, ZoneId.of("UTC"), now)
        val expectedStatus = ("ratelimited" + "x".repeat(50)).take(40)
        assertEquals("5시간 98% 남음(2시간 뒤) · 주간 70% 남음(2시간 21분 뒤) · 월간 $expectedStatus", formatted)
        assertFalse(formatted.contains("0분"))
        assertFalse(formatted.any { it.isISOControl() })

        val controlOnly = OpenCodeGo.Usage(listOf(OpenCodeGo.Window("5시간", 0.0, "\u0007\u0008", null)))
        assertEquals("5시간 상태 확인 필요", OpenCodeGo.formatUsage(controlOnly, ZoneId.of("UTC"), now))
    }

    private fun feedSse(accept: (String) -> Unit, vararg payloads: String) {
        payloads.forEach { payload ->
            accept("data: $payload")
            accept("")
        }
    }

    private class StaticResponseHost(
        private val entry: PluginSettingEntry,
        private val body: String,
    ) : PluginHost {
        override val appVersion = "test"
        override val apkPath = "/test/app.apk"
        override fun settingEntries(groupKey: String) = listOf(entry)
        override suspend fun shell(command: String, timeoutSeconds: Int): Result<ProcessResult> =
            Result.failure(UnsupportedOperationException())
        override suspend fun ensureDesktop() = Result.success(Unit)
        override suspend fun readAsset(path: String) = Result.failure<ByteArray>(UnsupportedOperationException())
        override fun progress(message: String) = Unit
        override suspend fun http(request: PluginHttpRequest): Result<PluginHttpResponse> =
            http(request, emptySet())
        override suspend fun http(
            request: PluginHttpRequest,
            protectedHeaders: Set<String>,
        ): Result<PluginHttpResponse> = Result.success(PluginHttpResponse(200, emptyMap(), body))
        override suspend fun httpStream(
            request: PluginHttpRequest,
            onLine: (String) -> Unit,
            protectedHeaders: Set<String>,
        ): Result<PluginHttpResponse> = Result.failure(UnsupportedOperationException())
    }
}
