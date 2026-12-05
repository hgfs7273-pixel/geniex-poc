package com.hgfs7273.geniexserver

import android.content.Context
import android.util.Log
import com.geniex.sdk.GenieXSdk
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.ModelManagerWrapper
import com.geniex.sdk.bean.ChatMessage
import com.geniex.sdk.bean.ComputeUnitValue
import com.geniex.sdk.bean.HubSource
import com.geniex.sdk.bean.LlmCreateInput
import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ModelConfig
import com.geniex.sdk.bean.ModelPullInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicBoolean

/**
 * GenieX LLM engine wrapper.
 *
 * Runtime: llama_cpp (GGUF) — nCtx configurable, compute defaults to Hexagon NPU.
 */
object LlmEngine {
    private const val TAG = "GeniexServer"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    var modelName: String = "unsloth/Qwen3-4B-Instruct-2507-GGUF"
    var precision: String = "Q4_0"
    var nCtx: Int = 32768
    var nGpuLayers: Int = 99

    private var llm: LlmWrapper? = null
    private var initialized = false
    val isModelReady = AtomicBoolean(false)

    fun init(context: Context, onLog: (String) -> Unit) {
        if (initialized) return
        GenieXSdk.getInstance().init(context)
        initialized = true
        onLog("GenieX SDK initialized")
    }

    /** Pull (download) the GGUF model. Blocking; emits progress via onLog. */
    fun pullModel(onLog: (String) -> Unit): Boolean {
        val input = ModelPullInput(
            model_name = modelName,
            precision = precision,
            hub = HubSource.HUGGINGFACE,
        )
        var ok = false
        runBlocking {
            ModelManagerWrapper.pullFlow(input).collect { event ->
                when (event) {
                    is ModelManagerWrapper.PullEvent.Progress -> {
                        val total = event.files.sumOf { if (it.total_bytes > 0) it.total_bytes else 0L }
                        val done = event.files.sumOf { it.downloaded_bytes }
                        if (total > 0) onLog("download ${done * 100 / total}%")
                    }
                    is ModelManagerWrapper.PullEvent.Completed -> {
                        ok = true
                        onLog("model downloaded")
                    }
                    is ModelManagerWrapper.PullEvent.Error -> {
                        onLog("download error: ${event.message}")
                    }
                }
            }
        }
        return ok
    }

    fun isPulled(): Boolean =
        runBlocking { runCatching { ModelManagerWrapper.getPaths(modelName) != null }.getOrDefault(false) }

    /** Load the model with our nCtx. Blocking. */
    fun load(onLog: (String) -> Unit): Boolean {
        if (llm != null) return true
        return runBlocking {
            val paths = ModelManagerWrapper.getPaths(modelName)
            if (paths == null) {
                onLog("model not pulled")
                return@runBlocking false
            }
            val result = LlmWrapper.builder().llmCreateInput(
                LlmCreateInput(
                    model_path = paths.model_path,
                    tokenizer_path = paths.tokenizer_path,
                    config = ModelConfig(nCtx = nCtx, nGpuLayers = nGpuLayers),
                    runtime_id = "llama_cpp",
                    compute_unit = ComputeUnitValue.NPU.value,
                ),
            ).build()
            result.onSuccess {
                llm = it
                isModelReady.set(true)
                onLog("model loaded (nCtx=$nCtx, nGpuLayers=$nGpuLayers, compute=NPU)")
            }.onFailure {
                isModelReady.set(false)
                onLog("load failed: ${it.message}")
            }.isSuccess
        }
    }

    /**
     * Run a chat completion. Returns the full generated text.
     * onToken is called per streamed token.
     */
    fun generate(
        messages: List<Pair<String, String>>, // (role, content)
        toolsJson: String?,
        enableThinking: Boolean,
        maxTokens: Int,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean,
    ): String {
        val wrapper = llm ?: throw IllegalStateException("model not loaded")
        val chats = messages.map { ChatMessage(it.first, it.second) }.toTypedArray()
        val templated = runBlocking {
            wrapper.applyChatTemplate(chats, toolsJson, enableThinking).getOrThrow()
        }
        val sb = StringBuilder()
        runBlocking {
            wrapper.generateStreamFlow(
                prompt = templated.formattedText,
                config = com.geniex.sdk.bean.GenerationConfig(maxTokens = maxTokens),
            ).collect { r ->
                when (r) {
                    is LlmStreamResult.Token -> {
                        sb.append(r.text)
                        onToken(r.text)
                    }
                    is LlmStreamResult.Completed -> Unit
                    is LlmStreamResult.Error -> throw r.throwable
                }
            }
        }
        return sb.toString()
    }

    fun resetChat() {
        // GenieX llama.cpp runtime keeps its own context; unloading clears it.
        // For simplicity we keep state; conversation cache is managed by template.
    }
}
