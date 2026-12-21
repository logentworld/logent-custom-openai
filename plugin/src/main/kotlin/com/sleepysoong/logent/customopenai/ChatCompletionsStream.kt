package com.sleepysoong.logent.customopenai

import com.sleepysoong.logent.plugin.ApiFunctionCall
import com.sleepysoong.logent.plugin.ApiMessage
import com.sleepysoong.logent.plugin.ApiToolCall
import com.sleepysoong.logent.plugin.ChatResult
import com.sleepysoong.logent.plugin.PluginAiException
import com.sleepysoong.logent.plugin.PluginAiStreamEvent
import java.util.TreeMap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** OpenAI 호환 Chat Completions SSE 스트림을 누적해 하나의 완료 응답으로 합쳐요. */
internal class ChatCompletionsStream(
    private val onEvent: (PluginAiStreamEvent) -> Unit,
) {
    private val text = StringBuilder(256)
    private var calls: TreeMap<Int, CallBuilder>? = null
    private val data = StringBuilder(256)
    private var sawData = false
    private var finished = false
    private var inputTokens: Int? = null
    private var outputTokens: Int? = null
    private var responseModel: String? = null

    val hasData: Boolean get() = sawData || text.isNotEmpty() || !calls.isNullOrEmpty()

    fun accept(line: String) {
        if (line.isBlank()) {
            flush()
            return
        }
        if (!line.startsWith("data:")) return
        data.appendSseDataLine(line)
        if (data.isSseDone()) flush()
    }

    fun finish(): ChatResult {
        flush()
        if (!finished) throw PluginAiException("OpenAI 호환 스트림이 완료되기 전에 끊겼어요.")
        if (!hasData) throw PluginAiException("OpenAI 호환 스트림에 응답 데이터가 없어요.")
        val content = text.toString()
        val toolCalls = calls?.entries?.mapNotNull { (index, builder) ->
            val name = builder.name.toString().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ApiToolCall(
                id = builder.id?.takeIf { it.isNotBlank() } ?: "call_$index",
                type = "function",
                function = ApiFunctionCall(name, builder.arguments.toString().ifEmpty { "{}" }),
            )
        }?.ifEmpty { null }
        if (content.isEmpty() && toolCalls == null) throw PluginAiException("OpenAI 호환 모델이 빈 응답을 반환했어요.")
        return ChatResult(
            message = ApiMessage(
                role = "assistant",
                content = content.takeIf { it.isNotEmpty() }?.let(::JsonPrimitive),
                toolCalls = toolCalls,
            ),
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            responseModel = responseModel,
        )
    }

    private fun flush() {
        if (data.isEmpty()) return
        if (data.isSseDone()) {
            data.setLength(0)
            finished = true
            return
        }
        val payload = data.takeTrimmedString()
        if (payload.isEmpty()) return
        sawData = true
        val root = runCatching { PluginJson.parseToJsonElement(payload).jsonObject }
            .getOrElse { throw PluginAiException("OpenAI 호환 스트림을 해석하지 못했어요.", cause = it) }
        root["error"]?.let { throw PluginAiException(streamError(it)) }
        root.stringValue("model")?.let { responseModel = it }
        (root["usage"] as? JsonObject)?.let { usage ->
            usage.intValue("prompt_tokens")?.let { inputTokens = it }
            usage.intValue("completion_tokens")?.let { outputTokens = it }
        }
        val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        if (choice?.stringValue("finish_reason") != null) finished = true
        val delta = choice?.get("delta") as? JsonObject ?: return
        delta.rawString("content")?.takeIf { it.isNotEmpty() }?.let {
            text.append(it)
            onEvent(PluginAiStreamEvent.Content(it))
        }
        val reasoning = delta.rawString("reasoning")?.takeIf { it.isNotEmpty() }
            ?: delta.rawString("reasoning_content")
        if (!reasoning.isNullOrEmpty()) onEvent(PluginAiStreamEvent.Reasoning(reasoning))
        val toolCalls = delta["tool_calls"] as? JsonArray ?: return
        val callMap = calls ?: TreeMap<Int, CallBuilder>().also { calls = it }
        for (i in 0 until toolCalls.size) {
            val call = toolCalls[i] as? JsonObject ?: continue
            val index = call.intValue("index") ?: 0
            val builder = callMap.getOrPut(index) { CallBuilder() }
            call.stringValue("id")?.let { builder.id = it }
            val function = call["function"] as? JsonObject ?: continue
            function.rawString("name")?.let { builder.name.append(it) }
            function.rawString("arguments")?.let { builder.arguments.append(it) }
        }
    }

    private fun streamError(element: JsonElement): String =
        (element as? JsonObject)?.rawString("message")
            ?: (element as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: "OpenAI 호환 스트림이 오류를 반환했어요."

    private class CallBuilder {
        var id: String? = null
        val name = StringBuilder()
        val arguments = StringBuilder()
    }
}
