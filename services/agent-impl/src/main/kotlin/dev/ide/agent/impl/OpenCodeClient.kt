package dev.ide.agent.impl

import dev.ide.agent.AgentEvent
import dev.ide.agent.AgentEventSink
import dev.ide.agent.AgentPermissionGate
import dev.ide.agent.LlmModelInfo
import dev.ide.agent.StopReason
import dev.ide.agent.TokenUsage
import dev.ide.agent.WriteRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Client for an `opencode serve` instance (v2 HTTP API), used to run OpenCode as the in-app agent.
 *
 * OpenCode keeps the session and its tools on the server, so the server must see the same project:
 * run it in the project directory, or set the session's directory to the project's path there.
 * See docs/opencode.md.
 *
 * shortcut: event mapping covers text, reasoning, tool calls, usage and permission prompts; opencode's
 * todos/plan and file diffs are not surfaced as the native agent's are. Upgrade when the chat needs
 * checklists or per-turn revert.
 */
class OpenCodeClient(
    baseUrl: String,
    private val password: String,
) {
    private val base = baseUrl.trim().trimEnd('/')
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val jsonMedia = "application/json".toMediaType()
    private val auth = "Basic " + Base64.getEncoder().encodeToString("opencode:$password".toByteArray())
    private val modelProviders = java.util.concurrent.ConcurrentHashMap<String, String>()

    suspend fun listModels(): List<LlmModelInfo> = withContext(Dispatchers.IO) {
        val body = get("/api/model")
        val data = Json.parseToJsonElement(body).jsonObject["data"]?.jsonArray ?: return@withContext emptyList()
        data.mapNotNull { element ->
            val m = element.jsonObject
            if (m["type"]?.jsonPrimitive?.contentOrNull != "chat") return@mapNotNull null
            if (m["enabled"]?.jsonPrimitive?.contentOrNull == "false") return@mapNotNull null
            val id = m["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val provider = m["providerID"]?.jsonPrimitive?.contentOrNull
            if (provider != null) modelProviders[id] = provider
            LlmModelInfo(id, m["name"]?.jsonPrimitive?.contentOrNull ?: id)
        }
    }

    /** Creates a session at [directory] (blank = the server's working directory) and returns its id. */
    suspend fun createSession(title: String, model: String, directory: String): String = withContext(Dispatchers.IO) {
        if (model.isNotBlank() && modelProviders.isEmpty()) runCatching { listModels() }
        val payload = buildJsonObject {
            put("title", title)
            if (directory.isNotBlank()) putJsonObject("location") { put("directory", directory) }
            modelRef(model)?.let { put("model", it) }
            // The project lives on the phone and reaches OpenCode through the client-MCP bridge, so the
            // server's own file and shell tools are refused. The bridge gates mutating MCP calls itself.
            putJsonArray("permissions") {
                add(buildJsonObject { put("action", "*"); put("resource", "*"); put("effect", "allow") })
                listOf(
                    "read", "edit", "write", "patch", "bash", "grep", "glob", "list",
                    "webfetch", "task", "skill", "external_directory",
                ).forEach { action ->
                    add(buildJsonObject { put("action", action); put("resource", "*"); put("effect", "deny") })
                }
            }
        }
        val body = post("/api/session", payload.toString())
        Json.parseToJsonElement(body).jsonObject["data"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
            ?: error("OpenCode did not return a session id.")
    }

    /** Sends [text] and streams the turn into [sink], answering permission prompts through [gate]. */
    suspend fun run(
        sessionId: String,
        text: String,
        model: String,
        sink: AgentEventSink,
        gate: AgentPermissionGate,
    ) = coroutineScope {
        // Each turn gets a fresh client, so the provider map must be read again before a model can be applied.
        if (model.isNotBlank() && modelProviders.isEmpty()) runCatching { listModels() }
        if (model.isNotBlank()) runCatching { setModel(sessionId, model) }
        val done = CompletableDeferred<String?>()
        val connected = CompletableDeferred<Unit>()
        var inputTokens = 0
        var outputTokens = 0
        var reasoningTokens = 0
        var cacheRead = 0
        var cacheWrite = 0
        val toolNames = HashMap<String, String>()
        val startedTools = HashSet<String>()

        val events = launch {
            try {
                eventStream { connected.complete(Unit) }.collect { event ->
                    val type = event["type"]?.jsonPrimitive?.contentOrNull ?: return@collect
                    val data = event["data"]?.jsonObject ?: return@collect
                    if (data["sessionID"]?.jsonPrimitive?.contentOrNull != sessionId) return@collect
                    when (type) {
                        "session.text.delta" ->
                            sink.emit(AgentEvent.AssistantTextDelta(data["delta"]?.jsonPrimitive?.contentOrNull.orEmpty()))
                        "session.reasoning.delta" ->
                            sink.emit(AgentEvent.AssistantThinkingDelta(data["delta"]?.jsonPrimitive?.contentOrNull.orEmpty()))
                        "session.tool.input.started" -> {
                            val id = data["id"]?.jsonPrimitive?.contentOrNull ?: return@collect
                            toolNames[id] = data["name"]?.jsonPrimitive?.contentOrNull ?: "tool"
                        }
                        "session.tool.input.ended" -> {
                            val id = data["id"]?.jsonPrimitive?.contentOrNull ?: return@collect
                            val input = data["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            startedTools += id
                            sink.emit(
                                AgentEvent.ToolCallStarted(
                                    id, toolNames[id] ?: "tool", toolSummary(toolNames[id] ?: "tool", input), input,
                                ),
                            )
                        }
                        "session.tool.called" -> {
                            val id = data["id"]?.jsonPrimitive?.contentOrNull ?: return@collect
                            if (id !in startedTools) {
                                startedTools += id
                                val input = data["input"]?.toString().orEmpty()
                                val name = toolNames[id] ?: "tool"
                                sink.emit(AgentEvent.ToolCallStarted(id, name, toolSummary(name, input), input))
                            }
                        }
                        "session.tool.success", "session.tool.failed" -> {
                            val id = data["id"]?.jsonPrimitive?.contentOrNull ?: return@collect
                            val ok = type == "session.tool.success"
                            if (id !in startedTools) {
                                startedTools += id
                                sink.emit(AgentEvent.ToolCallStarted(id, toolNames[id] ?: "tool", toolNames[id] ?: "tool", "{}"))
                            }
                            val textOut = toolOutput(data)
                            val summary = if (ok) firstLine(textOut) else errorText(data) ?: firstLine(textOut)
                            sink.emit(AgentEvent.ToolCallFinished(id, ok, summary.ifBlank { if (ok) "Done" else "Failed" }, textOut))
                        }
                        "session.step.ended" -> {
                            data["tokens"]?.jsonObject?.let { t ->
                                inputTokens += t.intValue("input")
                                outputTokens += t.intValue("output")
                                reasoningTokens += t.intValue("reasoning")
                                t["cache"]?.jsonObject?.let { c ->
                                    cacheRead += c.intValue("read")
                                    cacheWrite += c.intValue("write")
                                }
                            }
                        }
                        "permission.asked" -> {
                            val requestId = data["id"]?.jsonPrimitive?.contentOrNull ?: return@collect
                            val action = data["action"]?.jsonPrimitive?.contentOrNull ?: "tool"
                            val resources = data["resources"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                            val message = data["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            val allowed = gate.authorize(
                                WriteRequest(
                                    action,
                                    message.ifBlank { resources.firstOrNull()?.let { "$action $it" } ?: "Allow $action?" },
                                    resources.firstOrNull(),
                                ),
                            )
                            runCatching { replyPermission(sessionId, requestId, if (allowed) "once" else "reject") }
                        }
                        "session.execution.failed" -> {
                            val message = data["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                                ?: "OpenCode failed the turn."
                            if (!done.isCompleted) done.complete(message)
                        }
                        "session.execution.succeeded", "session.execution.interrupted", "session.idle" -> {
                            if (!done.isCompleted) done.complete(null)
                        }
                    }
                }
                if (!done.isCompleted) done.complete("OpenCode event stream closed before the turn finished.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!done.isCompleted) done.complete(e.message ?: "OpenCode event stream closed.")
            }
        }

        withTimeoutOrNull(5_000) { connected.await() }
        try {
            val body = post(
                "/api/session/$sessionId/prompt",
                buildJsonObject { put("text", text) }.toString(),
            )
            // A 2xx means the prompt is accepted; the events carry the answer.
        } catch (e: Throwable) {
            done.complete(e.message ?: "OpenCode did not accept the prompt.")
        }

        // shortcut: a stuck turn is cut after 30 minutes. Upgrade to an idle watchdog if tasks run longer.
        val failure = withTimeoutOrNull(30 * 60 * 1000L) { done.await() }
        events.cancel()
        if (failure == null && !done.isCompleted) error("OpenCode stopped responding.")
        if (failure != null) error(failure)
        sink.emit(
            AgentEvent.TurnCompleted(
                StopReason.END_TURN,
                TokenUsage(inputTokens, outputTokens + reasoningTokens, cacheRead, cacheWrite),
            ),
        )
    }

    suspend fun interrupt(sessionId: String) {
        withContext(Dispatchers.IO) {
            runCatching { post("/api/session/$sessionId/interrupt", "") }
        }
    }

    private suspend fun setModel(sessionId: String, model: String) {
        val ref = modelRef(model) ?: return
        withContext(Dispatchers.IO) {
            runCatching {
                post("/api/session/$sessionId/model", buildJsonObject { put("model", ref) }.toString())
            }
        }
    }

    private suspend fun replyPermission(sessionId: String, requestId: String, decision: String) {
        withContext(Dispatchers.IO) {
            post(
                "/api/session/$sessionId/permission/$requestId/reply",
                buildJsonObject { put("decision", decision) }.toString(),
            )
        }
    }

    private fun modelRef(model: String): JsonObject? {
        if (model.isBlank()) return null
        val provider = modelProviders[model] ?: return null
        return buildJsonObject {
            put("id", model)
            put("providerID", provider)
        }
    }

    private fun eventStream(onOpen: () -> Unit): Flow<JsonObject> = callbackFlow {
        val request = Request.Builder()
            .url(url("/api/event"))
            .header("Authorization", auth)
            .header("Accept", "text/event-stream")
            .build()
        val listener = object : EventSourceListener() {
            override fun onOpen(eventSource: EventSource, response: okhttp3.Response) = onOpen()

            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                runCatching { Json.parseToJsonElement(data).jsonObject }.getOrNull()
                    ?.let { trySendBlocking(it) }
            }

            override fun onClosed(eventSource: EventSource) {
                close()
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: okhttp3.Response?) {
                close(t ?: IllegalStateException("OpenCode event stream failed."))
            }
        }
        val source = EventSources.createFactory(http).newEventSource(request, listener)
        awaitClose { source.cancel() }
    }

    private fun url(path: String) = base + path

    private fun get(path: String): String {
        val request = Request.Builder().url(url(path)).header("Authorization", auth).build()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) error(httpError(path, response.code, body))
            return body
        }
    }

    private fun post(path: String, body: String): String {
        val request = Request.Builder()
            .url(url(path))
            .header("Authorization", auth)
            .post(body.toRequestBody(jsonMedia))
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) error(httpError(path, response.code, text))
            return text
        }
    }

    private fun httpError(path: String, code: Int, body: String) =
        "OpenCode $path returned HTTP $code: ${body.take(300)}"

    private fun JsonObject.intValue(key: String): Int =
        this[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0

    private fun toolOutput(data: JsonObject): String {
        val content = data["content"]?.jsonArray ?: return ""
        return content.joinToString("\n") { part ->
            val obj = part.jsonObject
            obj["text"]?.jsonPrimitive?.contentOrNull ?: obj.toString()
        }.take(16_000)
    }

    private fun errorText(data: JsonObject): String? =
        data["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull

    private fun firstLine(text: String): String =
        text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty().take(200)

    internal fun toolSummary(name: String, input: String): String {
        val path = runCatching {
            val obj = Json.parseToJsonElement(input).jsonObject
            listOf("path", "filePath", "filename", "file")
                .firstNotNullOfOrNull { obj[it]?.jsonPrimitive?.contentOrNull }
                ?: obj["command"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        return if (path.isNullOrBlank()) name else "$name ${path.take(120)}"
    }
}
