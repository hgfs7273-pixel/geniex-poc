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
    // Serializes load/unload/generate: reloading while a generation runs crashes natively.
    val modelLock = Object()
    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Try to acquire the engine; returns false if a generation is already running. */
    fun tryAcquire(): Boolean = busy.compareAndSet(false, true)
    fun release() = busy.set(false)
    var activeCompute: String = "?"
        private set
    val isModelReady = AtomicBoolean(false)

    fun init(context: Context, onLog: (String) -> Unit): Boolean {
        if (initialized) return true
        val latch = java.util.concurrent.CountDownLatch(1)
        var ok = false
        GenieXSdk.getInstance().init(
            context,
            object : GenieXSdk.InitCallback {
                override fun onSuccess() {
                    ok = true
                    latch.countDown()
                }
                override fun onFailure(reason: String) {
                    onLog("SDK init failure: $reason")
                    latch.countDown()
                }
            },
        )
        latch.await(60, java.util.concurrent.TimeUnit.SECONDS)
        initialized = ok
        onLog(if (ok) "GenieX SDK initialized (plugins registered)" else "GenieX SDK init did NOT succeed")
        return ok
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

    /** Unload current model instance (if any). */
    fun unload() {
        llm?.let {
            try { it.close() } catch (_: Exception) {}
        }
        llm = null
        isModelReady.set(false)
        activeCompute = "?"
    }

    /** Load the model with a specific compute unit / layer split. Blocking. */
    fun loadWith(unitLabel: String, gpuLayers: Int, nThreads: Int = 4, onLog: (String) -> Unit): Boolean {
        unload()
        return runBlocking {
            val paths = ModelManagerWrapper.getPaths(modelName)
            if (paths == null) {
                onLog("model not pulled")
                return@runBlocking false
            }
            val pluginId = paths.runtime_id.ifEmpty { "llama_cpp" }
            val unit = when (unitLabel.uppercase()) {
                "GPU" -> ComputeUnitValue.GPU.value
                "CPU" -> ComputeUnitValue.CPU.value
                else -> ComputeUnitValue.NPU.value
            }
            onLog("load: unit=$unitLabel layers=$gpuLayers threads=$nThreads")
            val result = LlmWrapper.builder().llmCreateInput(
                LlmCreateInput(
                    model_path = paths.model_path,
                    tokenizer_path = paths.tokenizer_path,
                    config = ModelConfig(
                        nCtx = nCtx,
                        nGpuLayers = gpuLayers,
                        nThreads = nThreads,
                        nThreadsBatch = nThreads,
                    ),
                    runtime_id = pluginId,
                    compute_unit = unit,
                ),
            ).build()
            if (result.isSuccess) {
                llm = result.getOrThrow()
                isModelReady.set(true)
                activeCompute = "$unitLabel/$gpuLayers"
                onLog("LOADED via $unitLabel (nGpuLayers=$gpuLayers, nCtx=$nCtx)")
                true
            } else {
                isModelReady.set(false)
                onLog("load failed: ${result.exceptionOrNull()?.message}")
                false
            }
        }
    }

    /** Load the model with our nCtx. Blocking. */
    fun load(onLog: (String) -> Unit): Boolean {
        if (llm != null) return true
        return runBlocking {
            val paths = ModelManagerWrapper.getPaths(modelName)
            if (paths == null) {
                onLog("model not pulled")
                return@runBlocking false
            }
            val pluginId = paths.runtime_id.ifEmpty { "llama_cpp" }
            onLog("runtime_id from paths='${paths.runtime_id}' -> use '$pluginId'")
            onLog("model_path=${paths.model_path}")
            // Try NPU(999) -> GPU(99) -> CPU(0). First that loads wins.
            val attempts = listOf(
                "NPU" to ComputeUnitValue.NPU.value,
                "GPU" to ComputeUnitValue.GPU.value,
                "CPU" to ComputeUnitValue.CPU.value,
            )
            for ((label, unit) in attempts) {
                val gpu = when (label) {
                    "NPU" -> 999
                    "GPU" -> 99
                    else -> 0
                }
                onLog("try compute=$label (nGpuLayers=$gpu) ...")
                val result = LlmWrapper.builder().llmCreateInput(
                    LlmCreateInput(
                        model_path = paths.model_path,
                        tokenizer_path = paths.tokenizer_path,
                        config = ModelConfig(nCtx = nCtx, nGpuLayers = gpu),
                        runtime_id = pluginId,
                        compute_unit = unit,
                    ),
                ).build()
                if (result.isSuccess) {
                    llm = result.getOrThrow()
                    isModelReady.set(true)
                    activeCompute = label
                    onLog("LOADED via $label (nCtx=$nCtx)")
                    return@runBlocking true
                } else {
                    onLog("  $label failed: ${result.exceptionOrNull()?.message}")
                }
            }
            isModelReady.set(false)
            onLog("all compute units failed")
            false
        }
    }

    data class GenResult(
        val text: String,
        val promptChars: Int,
        val promptTokensEst: Int,
        val actualPromptTokens: Int,
        val generatedTokens: Int,
        val promptTimeMs: Double,
        val decodeTimeMs: Double,
        val prefillSpeed: Double,
        val decodingSpeed: Double,
        val ttftMs: Double,
        val stopReason: String,
        val truncated: Boolean,
        val elapsedMs: Long,
    )

    /** Rough token estimate: CJK ~1 token/char, latin ~3.5 chars/token. */
    fun estimateTokens(text: String): Int {
        var cjk = 0
        var other = 0
        for (ch in text) {
            if (ch.code in 0x3000..0x9FFF || ch.code in 0xF900..0xFAFF) cjk++ else other++
        }
        return cjk + other / 3
    }

    /**
     * Run a chat completion. Returns stats + full generated text.
     * onToken is called per streamed token.
     */
    fun generate(
        messages: List<Pair<String, String>>, // (role, content)
        toolsJson: String?,
        enableThinking: Boolean,
        maxTokens: Int,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean,
    ): GenResult {
        val wrapper = llm ?: throw IllegalStateException("model not loaded")
        val chats = messages.map { ChatMessage(it.first, it.second) }.toTypedArray()
        val templated = runBlocking {
            wrapper.applyChatTemplate(chats, toolsJson, enableThinking).getOrThrow()
        }
        val promptChars = templated.formattedText.length
        val promptTokensEst = estimateTokens(templated.formattedText)
        val sb = StringBuilder()
        var tokens = 0
        var pTime = 0.0
        var dTime = 0.0
        var pSpeed = 0.0
        var dSpeed = 0.0
        var ttft = 0.0
        var stopReason = ""
        var actualPromptTokens = 0L
        val t0 = System.currentTimeMillis()
        runBlocking {
            wrapper.generateStreamFlow(
                prompt = templated.formattedText,
                config = com.geniex.sdk.bean.GenerationConfig(maxTokens = maxTokens),
            ).collect { r ->
                when (r) {
                    is LlmStreamResult.Token -> {
                        sb.append(r.text)
                        tokens++
                        onToken(r.text)
                    }
                    is LlmStreamResult.Completed -> {
                        val p = r.profile
                        pTime = p.promptTimeMs
                        dTime = p.decodeTimeMs
                        pSpeed = p.prefillSpeed
                        dSpeed = p.decodingSpeed
                        ttft = p.ttftMs
                        stopReason = p.stopReason ?: ""
                        actualPromptTokens = p.totalPromptTokens
                    }
                    is LlmStreamResult.Error -> throw r.throwable
                }
            }
        }
        return GenResult(
            text = sb.toString(),
            promptChars = promptChars,
            promptTokensEst = promptTokensEst,
            actualPromptTokens = if (actualPromptTokens > 0L) actualPromptTokens.toInt() else promptTokensEst,
            generatedTokens = tokens,
            promptTimeMs = pTime,
            decodeTimeMs = dTime,
            prefillSpeed = pSpeed,
            decodingSpeed = dSpeed,
            ttftMs = ttft,
            stopReason = stopReason,
            truncated = stopReason.contains("length", true) || stopReason.contains("max", true) || tokens >= maxTokens,
            elapsedMs = System.currentTimeMillis() - t0,
        )
    }

    fun resetChat() {
        // GenieX llama.cpp runtime keeps its own context; unloading clears it.
        // For simplicity we keep state; conversation cache is managed by template.
    }
}
