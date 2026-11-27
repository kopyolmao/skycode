package dev.ide.agent.impl

import dev.ide.agent.LlmClient
import dev.ide.agent.LlmModelInfo
import dev.ide.agent.LlmProvider
import dev.ide.agent.LlmRequest
import dev.ide.agent.LlmStreamEvent
import dev.ide.agent.ProviderConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

/**
 * OpenCode as a first-class entry in the provider list. It is not an LLM endpoint: the server runs its own
 * agent and tools, so the chat path talks to [OpenCodeClient] directly (see AgentBackend). This class only
 * supplies the provider card's identity and its live model list.
 */
class OpenCodeProvider : LlmProvider {
    override val id = ID
    override val displayName = "OpenCode"
    override val models: List<LlmModelInfo> = emptyList()
    override val defaultModel = ""

    override fun client(config: ProviderConfig): LlmClient = object : LlmClient {
        override fun chat(request: LlmRequest): kotlinx.coroutines.flow.Flow<LlmStreamEvent> = flow {
            emit(LlmStreamEvent.Failed("OpenCode runs on its server; select it to use the OpenCode agent."))
        }
    }

    override suspend fun listModels(config: ProviderConfig): List<LlmModelInfo> {
        val base = config.baseUrl?.takeIf { it.isNotBlank() } ?: return models
        return runCatching {
            withContext(Dispatchers.IO) { OpenCodeClient(base, config.apiKey).listModels() }
        }.getOrDefault(models)
    }

    companion object {
        const val ID = "opencode"
    }
}
