package dev.ide.agent.mcp

import dev.ide.agent.AgentPermissionGate
import dev.ide.agent.AgentTool
import dev.ide.agent.ToolArgs
import dev.ide.agent.ToolExecutionResult
import dev.ide.agent.WriteRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Hosts SkyCode's project tools as an MCP server over OpenCode's client-MCP WebSocket
 * (`GET /api/experimental/client-mcp`). OpenCode's agent then reads, searches and edits the phone's
 * project through the IDE, instead of the filesystem of the machine running `opencode serve`.
 *
 * The socket is outbound from the app to the server, so no adb forward, relay or open port is needed.
 * Mutating tools go through the same [AgentPermissionGate] as the in-app agent.
 */
class OpenCodeProjectBridge(
    baseUrl: String,
    password: String,
    private val tools: List<AgentTool>,
    private val gate: AgentPermissionGate,
    private val serverName: String = NAME,
    directory: String = "",
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()
    private val auth = "Basic " + Base64.getEncoder().encodeToString("opencode:$password".toByteArray())
    private val byName = tools.associateBy { it.spec.name }
    private val url = clientMcpUrl(baseUrl, serverName, directory)

    @Volatile private var socket: WebSocket? = null
    @Volatile private var opened = false

    /** Connects (or reuses) the socket; returns null on success or the failure to show. */
    suspend fun connect(timeoutMs: Long = 10_000): String? {
        if (opened && socket != null) return null
        close()
        val ready = CompletableDeferred<Unit>()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", auth)
            .build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened = true
                ready.complete(Unit)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { handle(text) }
                    .onSuccess { reply -> reply?.let { webSocket.send(it) } }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                opened = false
                if (!ready.isCompleted) ready.completeExceptionally(t)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                opened = false
            }
        })
        return try {
            withTimeoutOrNull(timeoutMs) { ready.await() }
            if (opened) null else "timed out connecting to $url"
        } catch (e: Throwable) {
            e.message ?: "could not connect to $url"
        }
    }

    fun close() {
        runCatching { socket?.cancel() }
        socket = null
        opened = false
    }

    /** Handles one JSON-RPC request frame; returns the response frame, or null for a notification. */
    private fun handle(text: String): String? {
        val message = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
        val id = message["id"] ?: return null
        val method = message["method"]?.jsonPrimitive?.contentOrNull ?: return null
        val params = message["params"]?.jsonObject ?: JsonObject(emptyMap())
        return when (method) {
            "initialize" -> response(
                id,
                buildJsonObject {
                    put("protocolVersion", params["protocolVersion"]?.jsonPrimitive?.contentOrNull ?: "2024-11-05")
                    put("capabilities", buildJsonObject { put("tools", buildJsonObject { }) })
                    put("serverInfo", buildJsonObject { put("name", serverName); put("version", "1.0.0") })
                    put("instructions", INSTRUCTIONS)
                },
            )
            "ping" -> response(id, buildJsonObject { })
            "tools/list" -> response(id, buildJsonObject { put("tools", toolList()) })
            "tools/call" -> response(id, callTool(params))
            "resources/list" -> response(id, buildJsonObject { put("resources", buildJsonArray { }) })
            "resources/templates/list" -> response(id, buildJsonObject { put("resourceTemplates", buildJsonArray { }) })
            "prompts/list" -> response(id, buildJsonObject { put("prompts", buildJsonArray { }) })
            else -> errorResponse(id, -32601, "Method not found: $method")
        }
    }

    private fun toolList(): JsonArray = buildJsonArray {
        tools.forEach { tool ->
            add(buildJsonObject {
                put("name", tool.spec.name)
                put("description", "SkyCode project (phone): ${tool.spec.description}")
                put("inputSchema", schema(tool.spec.parameters))
                put("annotations", buildJsonObject {
                    put("readOnlyHint", !tool.mutating)
                    put("destructiveHint", tool.spec.name in DESTRUCTIVE)
                    put("openWorldHint", false)
                })
            })
        }
    }

    private fun callTool(params: JsonObject): JsonObject {
        val name = params["name"]?.jsonPrimitive?.contentOrNull ?: return toolError("Missing tool name.")
        val tool = byName[name] ?: return toolError("No tool named \"$name\".")
        val args = MapToolArgs((params["arguments"] as? JsonObject)?.plain() ?: emptyMap<String, Any?>(), McpJson.mapper)
        if (tool.mutating) {
            val granted = runBlocking {
                gate.authorize(WriteRequest(name, tool.summarize(args), args.optString("path")))
            }
            if (!granted) return toolError("Permission denied: ${tool.summarize(args)} was not authorized.")
        }
        val result = runBlocking {
            try {
                tool.execute(args)
            } catch (t: Throwable) {
                ToolExecutionResult.error("Tool '$name' failed: ${t.message ?: t::class.simpleName}")
            }
        }
        return buildJsonObject {
            put("content", buildJsonArray {
                add(buildJsonObject { put("type", "text"); put("text", result.content) })
                result.images.forEach { image ->
                    add(buildJsonObject {
                        put("type", "image")
                        put("data", image.data)
                        put("mimeType", image.mediaType)
                    })
                }
            })
            put("isError", result.isError)
        }
    }

    private fun schema(parameters: String): JsonObject =
        if (parameters.isBlank()) buildJsonObject { put("type", "object"); put("properties", buildJsonObject { }) }
        else runCatching { Json.parseToJsonElement(parameters).jsonObject }
            .getOrElse { buildJsonObject { put("type", "object"); put("properties", buildJsonObject { }) } }

    private fun toolError(message: String): JsonObject = buildJsonObject {
        put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", message) }) })
        put("isError", true)
    }

    private fun response(id: JsonElement, result: JsonObject): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
    }.toString()

    private fun errorResponse(id: JsonElement, code: Int, message: String): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("error", buildJsonObject { put("code", code); put("message", message) })
    }.toString()

    private fun JsonObject.plain(): Map<String, Any?> = mapValues { (_, v) -> v.plainValue() }

    private fun JsonElement.plainValue(): Any? = when (this) {
        is JsonNull -> null
        is JsonObject -> plain()
        is JsonArray -> map { it.plainValue() }
        is JsonPrimitive -> when {
            isString -> content
            booleanOrNull != null -> boolean
            content.toLongOrNull() != null -> content.toLong()
            content.toDoubleOrNull() != null -> content.toDouble()
            else -> content
        }
    }

    private fun clientMcpUrl(baseUrl: String, name: String, directory: String): String {
        val base = baseUrl.trim().trimEnd('/')
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://")
        val sep = if ('?' in base) '&' else '?'
        val dir = if (directory.isBlank()) "" else
            "&location%5Bdirectory%5D=" + java.net.URLEncoder.encode(directory, Charsets.UTF_8.name())
        return "$base/api/experimental/client-mcp${sep}name=$name$dir"
    }

    companion object {
        const val NAME = "skycode"
        private val DESTRUCTIVE = setOf("delete_path", "write_file", "remove_module", "remove_dependency")
        private const val INSTRUCTIONS = "These tools act on the project open in SkyCode, an Android IDE " +
            "running on the user's phone. Use them for every project read, search, edit and diagnostic. " +
            "The filesystem of the machine running OpenCode is not this project."
    }
}
