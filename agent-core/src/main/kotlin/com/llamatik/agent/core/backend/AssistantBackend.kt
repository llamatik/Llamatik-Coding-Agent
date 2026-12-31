package com.llamatik.agent.core.backend

import com.llamatik.agent.core.model.ChatMessage

/** A LoRA adapter (GGUF) applied on top of the loaded local model. [scale] 1.0 = as trained. */
data class LoraAdapter(val path: String, val scale: Float = 1.0f)

data class BackendConfig(
    val modelIdOrPath: String,
    val temperature: Double,
    val maxTokens: Int,
    val contextLength: Int,
    val numThreads: Int,
    val useMmap: Boolean,
    val flashAttention: Boolean,
    val batchSize: Int,
    /** Number of model layers to offload to GPU. 0 = CPU only, -1 = all layers, -2 = the platform default. */
    val gpuLayers: Int = 0,
    val localOnly: Boolean,
    /** Nucleus sampling: only the smallest set of tokens whose probabilities add up to this is considered. */
    val topP: Double = 0.95,
    /** Only the [topK] most likely tokens are considered at each step. */
    val topK: Int = 40,
    /** Above 1.0 discourages repeating tokens already generated. */
    val repeatPenalty: Double = 1.1,
    /** LoRA adapters stacked on the local model; ignored by server backends. */
    val loraAdapters: List<LoraAdapter> = emptyList(),
)

enum class SessionTag { AGENT, CHAT, BENCHMARK }

data class GenerationRequest(
    val systemPrompt: String,
    val messages: List<ChatMessage>,
    val config: BackendConfig,
    val noThink: Boolean = false,
    val sessionTag: SessionTag = SessionTag.AGENT,
    /** Text to inject at the start of the assistant turn before generation begins (assistant prefill). */
    val assistantPrefill: String = "",
)

interface GenerationHandle {
    fun cancel()
    val isCancelled: Boolean
}

interface GenerationCallbacks {
    fun onStarted() {}
    fun onToken(token: String)
    fun onCompleted(fullText: String)
    fun onError(message: String, throwable: Throwable? = null)
}

interface AssistantBackend {
    fun isModelLoaded(): Boolean
    fun selectedModelLabel(): String
    fun isBaseModel(): Boolean = false
    fun generate(request: GenerationRequest, callbacks: GenerationCallbacks): GenerationHandle
}
