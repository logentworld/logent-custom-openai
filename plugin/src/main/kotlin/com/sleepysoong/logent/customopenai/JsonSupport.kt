package com.sleepysoong.logent.customopenai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 플러그인 전체에서 공유하는 스레드 안전 JSON 파서·직렬화기예요. */
internal val PluginJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

internal val EmptyJsonArray = JsonArray(emptyList())

private const val SSE_DONE = "[DONE]"
private val HEX_DIGITS = charArrayOf(
    '0', '1', '2', '3', '4', '5', '6', '7',
    '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
)

/** 공백 뒤에 '{'로 시작하는 본문만 JSON 객체로 해석해 HTML·일반 텍스트 오류의 예외 비용을 줄여요. */
internal fun parseJsonObjectOrNull(body: String): JsonObject? {
    var index = 0
    while (index < body.length && body[index].isWhitespace()) index++
    if (index >= body.length || body[index] != '{') return null
    return runCatching { PluginJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
}

internal fun JsonObject.rawString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.intValue(key: String): Int? =
    (this[key] as? JsonPrimitive)?.content?.toIntOrNull()

internal fun JsonObject.stringValue(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

internal fun JsonObject.stringValue(firstKey: String, secondKey: String): String? =
    stringValue(firstKey) ?: stringValue(secondKey)

internal fun JsonObject.stringValue(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
    stringValue(key)
}

internal fun JsonObject.longValue(key: String): Long? =
    (this[key] as? JsonPrimitive)?.content?.toLongOrNull()

internal fun JsonObject.longValue(firstKey: String, secondKey: String): Long? =
    longValue(firstKey) ?: longValue(secondKey)

internal fun JsonObject.longValue(vararg keys: String): Long? = keys.firstNotNullOfOrNull { key ->
    longValue(key)
}

internal fun JsonObject.apiMessage(): String? {
    val error = this["error"]
    return (stringValue("error_description") ?: when (error) {
        is JsonObject -> error.stringValue("message", "code")
        is JsonPrimitive -> error.content
        else -> stringValue("detail", "message")
    })?.trim()?.take(200)?.takeIf { it.isNotBlank() }
}

/** `data:` 접두사와 앞 공백을 중간 문자열 없이 바로 버퍼에 이어 붙여요. */
internal fun StringBuilder.appendSseDataLine(line: String) {
    var start = 5
    val end = line.length
    while (start < end && line[start].isWhitespace()) start++
    if (isNotEmpty()) append('\n')
    append(line, start, end)
}

/** 버퍼 내용을 문자열로 복사하지 않고 앞뒤 공백을 제외한 값이 `[DONE]`인지 확인해요. */
internal fun StringBuilder.isSseDone(): Boolean {
    var start = 0
    var end = length
    while (start < end && this[start].isWhitespace()) start++
    while (end > start && this[end - 1].isWhitespace()) end--
    if (end - start != SSE_DONE.length) return false
    for (i in 0 until SSE_DONE.length) {
        if (this[start + i] != SSE_DONE[i]) return false
    }
    return true
}

/** 앞뒤 공백을 뺀 문자열만 한 번 할당해 꺼내고 버퍼를 비워요. */
internal fun StringBuilder.takeTrimmedString(): String {
    var start = 0
    var end = length
    while (start < end && this[start].isWhitespace()) start++
    while (end > start && this[end - 1].isWhitespace()) end--
    val result = if (start >= end) "" else substring(start, end)
    setLength(0)
    return result
}

/** RFC 8259 규칙에 맞춰 JSON 문자열을 이스케이프해 버퍼에 바로 써요. */
internal fun StringBuilder.appendJsonString(value: String) {
    append('"')
    var lastCopied = 0
    val length = value.length
    for (i in 0 until length) {
        val ch = value[i]
        val escaped = when (ch) {
            '"' -> "\\\""
            '\\' -> "\\\\"
            '\b' -> "\\b"
            '\u000C' -> "\\f"
            '\n' -> "\\n"
            '\r' -> "\\r"
            '\t' -> "\\t"
            else -> if (ch < ' ') null else continue
        }
        if (i > lastCopied) append(value, lastCopied, i)
        if (escaped != null) {
            append(escaped)
        } else {
            val code = ch.code
            append("\\u00")
            append(HEX_DIGITS[(code ushr 4) and 0xF])
            append(HEX_DIGITS[code and 0xF])
        }
        lastCopied = i + 1
    }
    if (lastCopied < length) append(value, lastCopied, length)
    append('"')
}
