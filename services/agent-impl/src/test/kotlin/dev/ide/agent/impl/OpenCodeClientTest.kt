package dev.ide.agent.impl

import com.sun.net.httpserver.HttpServer
import dev.ide.agent.AgentEvent
import dev.ide.agent.AllowAllGate
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The OpenCode wire path a chat turn exercises, against a real HTTP server rather than recorded fixtures. */
class OpenCodeClientTest {
    private val client = OpenCodeClient("http://127.0.0.1:4096", "")

    @Test
    fun `OpenCode is a registered provider`() {
        assertEquals(OpenCodeProvider.ID, AgentProviders.registry().provider(OpenCodeProvider.ID)?.id)
    }

    @Test
    fun `tool summary names the file a tool call touches`() {
        assertEquals("write src/App.kt", client.toolSummary("write", """{"path":"src/App.kt","content":"x"}"""))
        assertEquals("bash ./gradlew test", client.toolSummary("bash", """{"command":"./gradlew test"}"""))
        assertEquals("read", client.toolSummary("read", "not json"))
    }

    @Test
    fun `a turn streams text, tool calls, usage and completion`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        val promptPosted = CountDownLatch(1)
        var modelBody = ""
        fun json(exchange: com.sun.net.httpserver.HttpExchange, body: String) {
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/api/model") { json(it, """{"data":[{"id":"m1","name":"M1","type":"chat","enabled":true,"providerID":"p"}]}""") }
        server.createContext("/api/session/ses_test/model") { modelBody = it.requestBody.readBytes().decodeToString(); json(it, """{"data":{}}""") }
        server.createContext("/api/session/ses_test/prompt") { promptPosted.countDown(); json(it, """{"data":{}}""") }
        server.createContext("/api/session") { json(it, """{"data":{"id":"ses_test"}}""") }
        server.createContext("/api/event") { exchange ->
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            val out = exchange.responseBody
            fun send(payload: String) {
                out.write("data: $payload\n\n".toByteArray())
                out.flush()
            }
            send("""{"type":"server.connected","data":{}}""")
            assertTrue(promptPosted.await(5, TimeUnit.SECONDS))
            send("""{"type":"session.text.delta","data":{"sessionID":"ses_test","delta":"Hello "}}""")
            send("""{"type":"session.text.delta","data":{"sessionID":"ses_test","delta":"there"}}""")
            send("""{"type":"session.tool.input.started","data":{"sessionID":"ses_test","id":"call_1","name":"read"}}""")
            send("""{"type":"session.tool.input.ended","data":{"sessionID":"ses_test","id":"call_1","text":"{\"path\":\"a.kt\"}"}}""")
            send("""{"type":"session.tool.called","data":{"sessionID":"ses_test","id":"call_1","input":{"path":"a.kt"},"executed":false}}""")
            send("""{"type":"session.tool.success","data":{"sessionID":"ses_test","id":"call_1","content":[{"type":"text","text":"file body"}],"executed":false}}""")
            send("""{"type":"session.step.ended","data":{"sessionID":"ses_test","finish":"stop","tokens":{"input":10,"output":5,"reasoning":2,"cache":{"read":3,"write":1}}}}""")
            send("""{"type":"session.execution.succeeded","data":{"sessionID":"ses_test"}}""")
            out.close()
        }
        server.start()
        try {
            val events = mutableListOf<AgentEvent>()
            runBlocking {
                OpenCodeClient("http://127.0.0.1:${server.address.port}", "").run(
                    "ses_test", "hi", "m1", { events += it }, AllowAllGate,
                )
            }
            assertEquals("Hello there", events.filterIsInstance<AgentEvent.AssistantTextDelta>().joinToString("") { it.text })
            assertEquals("read a.kt", events.filterIsInstance<AgentEvent.ToolCallStarted>().single().displaySummary)
            assertEquals("file body", events.filterIsInstance<AgentEvent.ToolCallFinished>().single().resultSummary)
            assertTrue(modelBody.contains("\"providerID\":\"p\""), modelBody)
            val usage = events.filterIsInstance<AgentEvent.TurnCompleted>().single().usage
            assertEquals(10, usage?.inputTokens)
            assertEquals(7, usage?.outputTokens)
            assertEquals(3, usage?.cacheReadTokens)
            assertEquals(1, usage?.cacheWriteTokens)
        } finally {
            server.stop(0)
        }
    }
}
