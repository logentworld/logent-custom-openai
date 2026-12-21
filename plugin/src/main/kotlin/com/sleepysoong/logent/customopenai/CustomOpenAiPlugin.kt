package com.sleepysoong.logent.customopenai

import com.sleepysoong.logent.plugin.PLUGIN_DERIVED_SETTINGS_API_VERSION
import com.sleepysoong.logent.plugin.ApiMessage
import com.sleepysoong.logent.plugin.ChatResult
import com.sleepysoong.logent.plugin.LogentPlugin
import com.sleepysoong.logent.plugin.PluginAiException
import com.sleepysoong.logent.plugin.PluginAiModel
import com.sleepysoong.logent.plugin.PluginAiProvider
import com.sleepysoong.logent.plugin.PluginAiRequest
import com.sleepysoong.logent.plugin.PluginAiSession
import com.sleepysoong.logent.plugin.PluginAiStreamEvent
import com.sleepysoong.logent.plugin.PluginDerivedSetting
import com.sleepysoong.logent.plugin.PluginDerivedSettings
import com.sleepysoong.logent.plugin.PluginDerivedSettingsHost
import com.sleepysoong.logent.plugin.PluginHost
import com.sleepysoong.logent.plugin.PluginHttpRequest
import com.sleepysoong.logent.plugin.PluginHttpResponse
import com.sleepysoong.logent.plugin.PluginService
import com.sleepysoong.logent.plugin.PluginSetting
import com.sleepysoong.logent.plugin.PluginSettingEntry
import com.sleepysoong.logent.plugin.PluginSettingGroup
import com.sleepysoong.logent.plugin.PluginSettingKind
import com.sleepysoong.logent.plugin.ToolSpec
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * 여러 OpenAI 호환·NVIDIA NIM·Codex 구독 프로필을 AI 제공자로 기여해요.
 * 인증과 모델은 프로필이 소유하며 모델 화면에서 키를 다시 입력하지 않아요.
 */
class CustomOpenAiPlugin internal constructor(private val usageDispatcher: CoroutineDispatcher) :
    LogentPlugin, PluginDerivedSettings {
    constructor() : this(Dispatchers.IO)
    override val id = "com.sleepysoong.logent.custom-openai"
    override val name = "AI 제공자"
    override val version = BuildConfig.PLUGIN_VERSION
    override val apiVersion = PLUGIN_DERIVED_SETTINGS_API_VERSION

    private val codexAuth = ConcurrentHashMap<String, CodexAuthStore>()
    private val usageCache = ConcurrentHashMap<String, CachedUsage>()
    private val usageJobs = mutableMapOf<String, UsageJob>()
    private val usageScope by lazy { CoroutineScope(SupervisorJob() + usageDispatcher) }

    override fun settingGroups() = SETTING_GROUPS

    override fun derivedSettings() = DERIVED_SETTINGS

    override fun services(host: PluginHost): List<PluginService> =
        host.settingEntries(PROVIDERS_GROUP).map { entry ->
            ProfileProvider(ProviderProfile(entry))
        }

    private inner class ProfileProvider(private val declared: ProviderProfile) : PluginAiProvider {
        override val id = declared.id
        override val name = declared.name
        // 사용량은 호스트 설정 목록이 파생 설정 스냅샷으로 보여 주므로 여기서는 종류만 표시해요.
        override val description: String get() = declared.type
        override val defaultModel = declared.model
        override val apiKeySetting: String? = null
        override val contextWindow: Int? = null
        override val models: List<PluginAiModel> =
            if (declared.isOpenCodeGo) OpenCodeGo.models() else emptyList()

        override fun open(host: PluginHost): PluginAiSession {
            val entry = host.settingEntries(PROVIDERS_GROUP).firstOrNull { it.id == declared.id }
                ?: throw PluginAiException("선택한 제공자 프로필이 삭제됐어요. 다른 프로필을 선택해 주세요.")
            val profile = ProviderProfile(entry)
            profile.validate()
            return when (profile.type) {
                CODEX_TYPE -> CodexSession(
                    host, profile,
                    codexAuth.getOrPut(profile.id) { CodexAuthStore() }.credentials(profile.authJson),
                )
                else -> CustomSession(host, profile, entry)
            }
        }
    }

    private inner class CustomSession(
        private val host: PluginHost,
        private val profile: ProviderProfile,
        entry: PluginSettingEntry,
    ) : RequestSession() {
        private val endpoint = profile.chatCompletionsEndpoint
        private val userAgent = "${OpenCodeGo.USER_AGENT}${host.appVersion}"
        private val authHeader = if (profile.apiKey.isNotEmpty()) "Bearer ${profile.apiKey}" else null

        /** API 5 파생 설정을 지원하지 않는 호스트에서는 null이에요. */
        private val derivedHost = host as? PluginDerivedSettingsHost

        /**
         * open 시점의 사용량 파생 필드 revision이에요.
         * 실행 시작에 고정한 필드 값과 같은 스냅샷에서만 캡처해, 그 사이 설정이 바뀌었으면
         * 사용량 조회를 건너뛰어요. revision은 값 비교에만 쓰고 로그·문자열 표현에 남기지 않아요.
         */
        private val usageRevision: String? = if (!profile.isOpenCodeGo) {
            null
        } else {
            runCatching {
                derivedHost?.derivedSettingSnapshots(PROVIDERS_GROUP)
                    ?.firstOrNull { snapshot ->
                        snapshot.entry.id == profile.id &&
                            USAGE_DEPENDENCIES.all { key ->
                                snapshot.entry.values[key].orEmpty() == entry.values[key].orEmpty()
                            }
                    }
                    ?.revisions?.get(USAGE_KEY)
            }.getOrNull()
        }

        /** Go는 호스트가 제공한 실제 대화 ID로 요청을 라우팅해요. */
        private val goSessionId: String? = if (profile.isOpenCodeGo) {
            OpenCodeGo.sessionId(host.aiConversationId)
        } else {
            null
        }

        /** 다른 출처로 리다이렉트될 때 대화 식별자를 넘기지 않도록 호스트에 직접 알려요. */
        private val protectedHeaders: Set<String> =
            if (goSessionId == null) emptySet() else GO_PROTECTED_HEADERS

        override suspend fun complete(request: PluginAiRequest): ChatResult = runRequest {
            val result = completeOnce(request)
            currentCoroutineContext().ensureActive()
            scheduleUsage()
            result
        }

        override suspend fun completeStreaming(
            request: PluginAiRequest,
            onEvent: (PluginAiStreamEvent) -> Unit,
        ): ChatResult = runRequest {
            val result = completeStreamingOnce(request, onEvent)
            currentCoroutineContext().ensureActive()
            scheduleUsage()
            result
        }

        private suspend fun completeOnce(request: PluginAiRequest): ChatResult {
            val response = host.http(httpRequest(request, stream = false), protectedHeaders).getOrThrow()
            ensureSuccess(response, modelFor(request))
            return parseCompletion(response.body)
        }

        private suspend fun completeStreamingOnce(
            request: PluginAiRequest,
            onEvent: (PluginAiStreamEvent) -> Unit,
        ): ChatResult {
            val state = ChatCompletionsStream(onEvent)
            val result = host.httpStream(httpRequest(request, stream = true), state::accept, protectedHeaders)
            if (result.exceptionOrNull() is UnsupportedOperationException) {
                return completeOnce(request)
            }
            val response = result.getOrThrow()
            ensureSuccess(response, modelFor(request))
            // 일부 OpenAI 호환 서버는 stream:true를 무시하고 일반 JSON을 돌려줘요.
            if (!state.hasData && response.body.isNotBlank()) return parseCompletion(response.body)
            return state.finish()
        }

        /**
         * 모델은 프로필이 소유하지만, 사용자가 모델 화면에서 고른 값이 있으면 그 값을 써요.
         * 폼 기본값인 OpenAI 모델은 "아직 고르지 않음"으로 보고 프로필 값으로 되돌려요.
         */
        private fun modelFor(request: PluginAiRequest): String =
            request.model.trim().takeUnless { it.isEmpty() || (profile.isOpenCodeGo && it == OPENAI_MODEL) }
                ?: profile.model

        private fun httpRequest(request: PluginAiRequest, stream: Boolean): PluginHttpRequest =
            PluginHttpRequest(
                method = "POST",
                url = endpoint,
                headers = buildMap(5) {
                    if (authHeader != null) put("Authorization", authHeader)
                    put("Content-Type", "application/json")
                    put("Accept", if (stream) "text/event-stream" else "application/json")
                    put("User-Agent", userAgent)
                    if (goSessionId != null) put(OpenCodeGo.SESSION_HEADER, goSessionId)
                },
                body = requestBody(request, stream),
                timeoutSeconds = 120,
                maxResponseBytes = 4 * 1024 * 1024,
            )

        /**
         * 메시지마다 중간 JsonObject 트리를 만들지 않고 바로 JSON 문자열을 조립해요.
         *
         * 도구 스키마는 `type`을 반드시 포함해요. kotlinx.serialization은 기본값을 생략하므로
         * [ToolSpec]을 그대로 직렬화하면 `"type":"function"`이 빠지고 게이트웨이가 도구를
         * 무시해요. 그래서 필수 필드를 직접 써요.
         */
        private fun requestBody(request: PluginAiRequest, stream: Boolean): String =
            buildString(256 + request.messages.size * 128 + request.tools.size * 192) {
                append("{\"model\":")
                appendJsonString(modelFor(request))
                append(",\"stream\":")
                append(stream)
                append(",\"messages\":[")
                request.messages.forEachIndexed { index, message ->
                    if (index > 0) append(',')
                    append(PluginJson.encodeToString(ApiMessage.serializer(), message))
                }
                append(']')
                if (request.tools.isNotEmpty()) {
                    append(",\"tools\":[")
                    appendToolsJson(request.tools)
                    append("],\"tool_choice\":\"auto\"")
                }
                if (stream) {
                    append(",\"stream_options\":{\"include_usage\":true}")
                }
                append('}')
            }

        private fun StringBuilder.appendToolsJson(tools: List<ToolSpec>) {
            tools.forEachIndexed { index, tool ->
                if (index > 0) append(',')
                append("{\"type\":")
                appendJsonString(tool.type.ifBlank { "function" })
                append(",\"function\":{\"name\":")
                appendJsonString(tool.function.name)
                append(",\"description\":")
                appendJsonString(tool.function.description)
                append(",\"parameters\":")
                append(tool.function.parameters.toString())
                append("}}")
            }
        }

        /**
         * 프로필마다 조회 하나와 마지막 대기 요청 하나만 유지해요. 취소된 연결이 실제로
         * 끝난 뒤에만 대기 요청을 시작하며 대화는 조회를 기다리지 않아요.
         */
        private fun scheduleUsage() {
            if (!profile.isOpenCodeGo) return
            val revision = usageRevision ?: return
            // open 뒤에 일반 필드가 바뀌었으면 잠금을 잡기 전에 빠르게 건너뛰어요.
            if (currentUsageRevision() != revision) return
            val nowNanos = System.nanoTime()
            val job = synchronized(usageJobs) {
                val running = usageJobs[profile.id]
                val cached = usageCache[profile.id]
                if (cached != null && cached.revision == revision &&
                    (nowNanos - cached.readAtNanos) in 0L until USAGE_CACHE_NANOS
                ) {
                    running?.pending = null
                    if (running != null && running.revision != revision) running.job.cancel()
                    return
                }
                if (running != null) {
                    if (running.revision == revision && !running.job.isCancelled) {
                        running.pending = null
                    } else {
                        running.pending = this
                        running.job.cancel()
                    }
                    return
                }
                val task = usageScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val updated = withTimeout(20_000) { refreshUsage(revision) }
                        currentCoroutineContext().ensureActive()
                        if (updated != null) usageCache[profile.id] = updated
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // 사용량 조회는 선택 사항이며 대화는 이미 성공했어요.
                    }
                }
                val slot = UsageJob(revision, task)
                usageJobs[profile.id] = slot
                task.invokeOnCompletion {
                    val pending = synchronized(usageJobs) {
                        if (usageJobs[profile.id] === slot) {
                            usageJobs.remove(profile.id)
                            slot.pending
                        } else {
                            null
                        }
                    }
                    pending?.scheduleUsage()
                }
                task
            }
            job.start()
        }

        /** 지금 호스트가 발급한 사용량 revision이에요. 항목이 없거나 미지원이면 null이에요. */
        private fun currentUsageRevision(): String? = runCatching {
            derivedHost?.derivedSettingSnapshots(PROVIDERS_GROUP)
                ?.firstOrNull { it.entry.id == profile.id }
                ?.revisions?.get(USAGE_KEY)
        }.getOrNull()

        private suspend fun refreshUsage(revision: String): CachedUsage? {
            val url = OpenCodeGo.usageUrl(profile.endpointUri) ?: return null
            val request = PluginHttpRequest(
                method = "GET",
                url = url,
                headers = buildMap(3) {
                    if (authHeader != null) put("Authorization", authHeader)
                    put("Accept", "application/json")
                    put("User-Agent", userAgent)
                },
                timeoutSeconds = 20,
                maxResponseBytes = 64 * 1024,
            )
            currentCoroutineContext().ensureActive()
            // 네트워크 요청을 보내기 직전에 revision이 그대로인지 한 번 더 확인해요.
            if (currentUsageRevision() != revision) return null
            val response = host.http(request, emptySet()).getOrThrow()
            currentCoroutineContext().ensureActive()
            if (response.status !in 200..299) return null
            val usage = OpenCodeGo.parseUsage(response.body) ?: return null
            val text = OpenCodeGo.formatUsage(usage, ZoneId.systemDefault(), Instant.now())
            // revision이 바뀌었으면(설정 변경·삭제·재생성) 호스트가 false를 돌려줘요.
            val written = derivedHost?.writeDerivedSettingIfCurrent(
                PROVIDERS_GROUP,
                profile.id,
                USAGE_KEY,
                revision,
                text,
            )?.getOrNull() == true
            return if (written) CachedUsage(revision, System.nanoTime()) else null
        }

        private fun ensureSuccess(response: PluginHttpResponse, model: String) {
            if (response.status in 200..299) return
            val detail = errorMessage(response.body)
            if (profile.type == NVIDIA_TYPE) {
                val message = when (response.status) {
                    401 -> "NVIDIA API 키가 거부됐어요. build.nvidia.com에서 키를 다시 확인해 주세요."
                    402 -> "NVIDIA 크레딧이 부족해요. build.nvidia.com에서 결제 정보를 확인해 주세요."
                    403 -> "이 모델에 접근할 수 없어요. NVIDIA 계정의 모델 접근 권한을 확인해 주세요."
                    404 -> "NVIDIA 모델 또는 엔드포인트를 찾을 수 없어요. 프로필의 모델 ID를 확인해 주세요."
                    429 -> "NVIDIA 요청 한도를 초과했어요. 잠시 후 다시 시도해 주세요."
                    in 500..599 -> "NVIDIA 서버 오류예요. 잠시 후 다시 시도해 주세요."
                    else -> "NVIDIA 요청이 실패했어요. (HTTP ${response.status})"
                }
                throw PluginAiException(
                    message + detail?.let { " · $it" }.orEmpty(),
                    response.status, response.retryAfterSeconds(),
                )
            }
            if (profile.isOpenCodeGo) {
                val hint = OpenCodeGo.errorHint(response.status, detail, model)
                val message = hint.ifBlank { detail ?: "OpenCode Go가 ${response.status}로 응답했어요." }
                throw PluginAiException(
                    if (detail != null && hint.isNotBlank() && !detail.contains("Model is unavailable")) {
                        "$message · $detail"
                    } else {
                        message
                    },
                    response.status, response.retryAfterSeconds(),
                )
            }
            val message = detail ?: "OpenAI 호환 서버가 ${response.status}로 응답했어요."
            val hint = if (response.status == 402 &&
                message.contains("Insufficient account funds", ignoreCase = true) &&
                OpenCodeGo.isPayAsYouGoEndpoint(endpoint)
            ) {
                " OpenCode Go 구독은 일반 /inference 경로가 아니라 " +
                    "https://opencode.ai/inference/go/openai/v1/chat/completions 또는 " +
                    "https://opencode.ai/zen/go/v1/chat/completions 에서만 적용돼요. " +
                    "플러그인 설정의 endpoint를 Go 주소로 바꿔 주세요."
            } else {
                ""
            }
            throw PluginAiException(message + hint, response.status, response.retryAfterSeconds())
        }

        private fun parseCompletion(body: String): ChatResult {
            val root = parseObject(body)
            root["error"]?.let { throw PluginAiException(errorText(it)) }
            val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
            val message = choice?.get("message")
                ?.let { PluginJson.decodeFromJsonElement(ApiMessage.serializer(), it) }
                ?: throw PluginAiException("OpenAI 호환 응답에 message가 없어요.")
            val usage = root["usage"] as? JsonObject
            return ChatResult(
                message = message,
                inputTokens = usage?.intValue("prompt_tokens"),
                outputTokens = usage?.intValue("completion_tokens"),
                responseModel = root.stringValue("model"),
            )
        }

        private fun parseObject(body: String): JsonObject =
            runCatching { PluginJson.parseToJsonElement(body).jsonObject }
                .getOrElse { throw PluginAiException("OpenAI 호환 응답을 해석하지 못했어요.", cause = it) }

        private fun errorMessage(body: String): String? {
            val root = parseJsonObjectOrNull(body) ?: return null
            return root["error"]?.let(::errorText)
                ?: root.rawString("detail")
                ?: root.rawString("message")
        }

        private fun errorText(element: JsonElement): String =
            (element as? JsonObject)?.rawString("message")
                ?: (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: "OpenAI 호환 서버가 요청을 거부했어요."
    }

    /**
     * 60초 재사용 판단에 쓰는 값이에요.
     * revision은 불투명 토큰이라 data class 문자열 표현에 노출되지 않도록 일반 클래스로 둬요.
     */
    private class CachedUsage(val revision: String, val readAtNanos: Long)

    private class UsageJob(
        val revision: String,
        val job: Job,
        var pending: CustomSession? = null,
    )

    companion object {
        private const val USAGE_CACHE_NANOS = 60_000_000_000L
        private const val USAGE_KEY = "usage"

        /** 사용량을 무효화해야 하는 같은 그룹의 일반 필드예요. */
        private val USAGE_DEPENDENCIES = listOf("type", "endpoint", "model", "api-key")
        private val GO_PROTECTED_HEADERS = setOf(OpenCodeGo.SESSION_HEADER)

        private val SETTING_GROUPS = listOf(
            PluginSettingGroup(
                key = PROVIDERS_GROUP,
                title = "제공자",
                description = "서로 다른 서버·계정·모델을 프로필별로 관리해요.",
                itemTitleKey = "name",
                addLabel = "제공자 추가",
                fields = listOf(
                    PluginSetting("name", "이름", defaultValue = "AI 제공자"),
                    PluginSetting(
                        "type", "종류",
                        kind = PluginSettingKind.SELECT,
                        defaultValue = OPENAI_TYPE,
                        options = listOf(OPENAI_TYPE, NVIDIA_TYPE, CODEX_TYPE),
                    ),
                    PluginSetting(
                        "endpoint", "Endpoint",
                        description = "HTTPS base 또는 전체 요청 주소예요. NVIDIA·Codex에서는 비우거나 OpenAI 기본값을 두면 종류별 기본 주소를 써요. OpenCode Go는 https://opencode.ai/inference/go 또는 https://opencode.ai/zen/go/v1을 넣어요.",
                        defaultValue = OPENAI_ENDPOINT,
                    ),
                    PluginSetting(
                        "model", "모델",
                        description = "이 프로필이 실행할 모델 ID예요. NVIDIA·Codex·OpenCode Go에서는 비우거나 OpenAI 기본값을 두면 종류별 기본 모델을 써요.",
                        defaultValue = OPENAI_MODEL,
                    ),
                    PluginSetting(
                        "api-key", "API 키",
                        description = "선택 입력이에요. 키 없는 OpenAI 호환 서버는 인증 헤더를 보내지 않아요. NVIDIA는 키가 필요해요.",
                        kind = PluginSettingKind.SECRET,
                    ),
                    PluginSetting(
                        "auth-json", "Codex 인증 JSON",
                        description = "선택 입력이에요. 비어 있으면 최초 요청 때 Termux의 ~/.codex/auth.json을 읽고 갱신 토큰을 이 프로필에 저장해요.",
                        kind = PluginSettingKind.SECRET,
                    ),
                ),
            ),
        )

        private val DERIVED_SETTINGS = listOf(
            PluginDerivedSetting(
                groupKey = PROVIDERS_GROUP,
                key = USAGE_KEY,
                title = "OpenCode Go 사용량",
                description = "Go 프로필의 5시간·주간·월간 남은 사용량과 리셋 시각이에요.",
                dependencyKeys = USAGE_DEPENDENCIES,
            ),
        )
    }
}
