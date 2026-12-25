package io.github.tokenbleed.pocketmind

import android.os.Build
import android.util.Log
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.bridge.WritableMap
import com.facebook.react.modules.core.DeviceEventManagerModule
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import io.github.tokenbleed.pocketmind.specs.NativeLitertLmSpec
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

/**
 * TurboModule wrapping Google's LiteRT-LM engine so `.litertlm` models can run on the
 * Tensor G5 NPU through the Tachyon compute service.
 *
 * The NPU dispatch plugin (libLiteRtDispatch_GoogleTensor.so) is dlopen'ed by name from
 * the app's native library directory, which is why [Backend.NPU] is given that directory.
 * Only `.litertlm` bundles are accepted; GGUF stays on the llama.rn path.
 */
class LitertLmModule(reactContext: ReactApplicationContext) :
    NativeLitertLmSpec(reactContext) {

  private class Instance(val engine: Engine, @Volatile var conversation: Conversation?)

  private val instances = ConcurrentHashMap<Long, Instance>()
  private val nextHandle = AtomicLong(1)
  private val ioExecutor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "LitertLmEngine").apply { priority = Thread.NORM_PRIORITY - 1 }
  }

  init {
    if (Build.SUPPORTED_64_BIT_ABIS.none { it == "arm64-v8a" }) {
      Log.w(TAG, "No arm64-v8a ABI; LiteRT-LM engine will not load")
    }
  }

  override fun getName(): String = NativeLitertLmSpec.NAME

  override fun addListener(eventName: String) {}

  override fun removeListeners(count: Double) {}

  // ---- probe --------------------------------------------------------------------------

  override fun probe(modelPath: String, backend: String, promise: Promise) {
    val libDir = reactApplicationContext.applicationInfo.nativeLibraryDir
    val npuReason = when {
      !modelPath.endsWith(LITERTLM_EXT, ignoreCase = true) ->
        "not a $LITERTLM_EXT bundle"
      !File(modelPath).isFile ->
        "model file not found"
      Build.SUPPORTED_64_BIT_ABIS.none { it == "arm64-v8a" } ->
        "device has no arm64-v8a ABI"
      else -> null
    }
    val requestedNpu = backend == BACKEND_NPU
    promise.resolve(
      infoMap(
        path = modelPath,
        backend = if (requestedNpu && npuReason == null) BACKEND_NPU else BACKEND_CPU,
        npuAvailable = requestedNpu && npuReason == null,
        nativeLibraryDir = libDir,
        reason = npuReason,
      )
    )
  }

  // ---- load ---------------------------------------------------------------------------

  override fun load(options: ReadableMap, promise: Promise) {
    val modelPath = options.getString("modelPath")
    if (modelPath == null) {
      promise.reject(E_ARGS, "modelPath is required")
      return
    }
    if (!modelPath.endsWith(LITERTLM_EXT, ignoreCase = true)) {
      promise.reject(
        E_FORMAT,
        "LiteRT-LM runs $LITERTLM_EXT bundles only; load GGUF models with the llama.cpp engine",
      )
      return
    }
    if (!File(modelPath).isFile) {
      promise.reject(E_ARGS, "model file not found: $modelPath")
      return
    }

    val libDir = reactApplicationContext.applicationInfo.nativeLibraryDir
    val wantNpu = options.getString("backend") == BACKEND_NPU
    val backend: Backend =
      when {
        wantNpu -> Backend.NPU(libDir)
        options.getString("backend") == BACKEND_GPU -> Backend.GPU()
        else -> Backend.CPU()
      }

    val maxNumTokens =
      if (options.hasKey("maxNumTokens") && !options.isNull("maxNumTokens")) {
        options.getInt("maxNumTokens")
      } else {
        null
      }
    val cacheDir = reactApplicationContext.cacheDir.absolutePath

    ioExecutor.execute {
      try {
        val engine =
          Engine(
            EngineConfig(
              modelPath = modelPath,
              backend = backend,
              visionBackend = backend,
              // The audio executor only supports CPU, GPU and GPU_ARTISAN; passing the
              // NPU here fails at initialize() with INVALID_ARGUMENT (same rule Box follows).
              audioBackend = if (backend is Backend.NPU) Backend.CPU() else backend,
              maxNumTokens = maxNumTokens,
              cacheDir = cacheDir,
            )
          )
        engine.initialize()

        val systemInstruction =
          options.getString("systemInstruction")?.takeIf { it.isNotBlank() }
        val handle = nextHandle.getAndIncrement()
        val instance = Instance(engine, null)
        instance.conversation = newConversation(instance, options, systemInstruction)
        instances[handle] = instance

        promise.resolve(
          Arguments.createMap().apply {
            putDouble("handle", handle.toDouble())
            putMap(
              "info",
              infoMap(
                path = modelPath,
                backend = backendName(backend),
                npuAvailable = backend is Backend.NPU,
                nativeLibraryDir = libDir,
                reason = null,
              ),
            )
          }
        )
      } catch (t: Throwable) {
        Log.e(TAG, "load failed", t)
        promise.reject(E_LOAD, t.message ?: t.javaClass.simpleName, t)
      }
    }
  }

  // ---- generate -----------------------------------------------------------------------

  override fun generate(handle: Double, params: ReadableMap, promise: Promise) {
    val instance = instances[handle.toLong()]
    if (instance == null) {
      promise.reject(E_HANDLE, "unknown engine handle $handle")
      return
    }
    val conversation = instance.conversation
    if (conversation == null || !conversation.isAlive) {
      promise.reject(E_HANDLE, "conversation is closed")
      return
    }
    val prompt = params.getString("prompt")
    if (prompt.isNullOrBlank()) {
      promise.reject(E_ARGS, "prompt is required")
      return
    }

    val started = System.currentTimeMillis()
    val builder = StringBuilder()
    val tokens = AtomicInteger(0)
    val stopped = AtomicBoolean(false)
    // The callback may deliver onDone and onError for the same request; settle once.
    val settled = AtomicBoolean(false)

    try {
      conversation.sendMessageAsync(
        Contents.of(prompt),
        object : MessageCallback {
          override fun onMessage(message: com.google.ai.edge.litertlm.Message) {
            val piece = message.toString()
            if (piece.isEmpty()) return
            builder.append(piece)
            emitToken(handle.toLong(), piece, builder.toString())
          }

          override fun onDone() {
            stopped.set(true)
            resolveCompletion(promise, settled, builder.toString(), tokens.get(), started)
          }

          override fun onError(throwable: Throwable) {
            stopped.set(true)
            if (throwable is CancellationException) {
              Log.i(TAG, "generation cancelled")
              resolveCompletion(promise, settled, builder.toString(), tokens.get(), started)
            } else if (settled.compareAndSet(false, true)) {
              Log.e(TAG, "generation failed", throwable)
              promise.reject(E_GEN, throwable.message ?: throwable.javaClass.simpleName, throwable)
            }
          }
        },
        emptyMap(),
      )
    } catch (t: Throwable) {
      Log.e(TAG, "sendMessageAsync threw", t)
      promise.reject(E_GEN, t.message ?: t.javaClass.simpleName, t)
      return
    }

    // Hard stop on maxTokens when the caller set one. The runtime keeps generating
    // until an end token otherwise.
    val maxTokens =
      if (params.hasKey("maxTokens") && !params.isNull("maxTokens")) {
        params.getInt("maxTokens")
      } else {
        0
      }
    if (maxTokens > 0) {
      Thread {
        while (!stopped.get() && tokens.get() < maxTokens) {
          try {
            Thread.sleep(10)
          } catch (e: InterruptedException) {
            return@Thread
          }
        }
        if (!stopped.get()) {
          try {
            conversation.cancelProcess()
          } catch (_: Throwable) {}
        }
      }
        .apply { isDaemon = true }
        .start()
    }
  }

  // ---- reset --------------------------------------------------------------------------

  override fun reset(handle: Double, options: ReadableMap, promise: Promise) {
    val instance = instances[handle.toLong()]
    if (instance == null) {
      promise.reject(E_HANDLE, "unknown engine handle $handle")
      return
    }
    val systemInstruction = options.getString("systemInstruction")?.takeIf { it.isNotBlank() }
    ioExecutor.execute {
      try {
        instance.conversation?.let {
          try {
            it.cancelProcess()
            it.close()
          } catch (t: Throwable) {
            Log.w(TAG, "old conversation close failed: ${t.message}")
          }
        }
        instance.conversation = newConversation(instance, options, systemInstruction)
        promise.resolve(null)
      } catch (t: Throwable) {
        Log.e(TAG, "reset failed", t)
        instance.conversation = null
        promise.reject(E_GEN, t.message ?: t.javaClass.simpleName, t)
      }
    }
  }

  // ---- cancel / release ---------------------------------------------------------------

  override fun cancel(handle: Double) {
    val instance = instances[handle.toLong()] ?: return
    instance.conversation?.let {
      try {
        it.cancelProcess()
      } catch (t: Throwable) {
        Log.w(TAG, "cancel failed: ${t.message}")
      }
    }
  }

  override fun release(handle: Double) {
    val instance = instances.remove(handle.toLong()) ?: return
    ioExecutor.execute {
      try {
        instance.conversation?.close()
      } catch (t: Throwable) {
        Log.w(TAG, "conversation close failed: ${t.message}")
      }
      try {
        instance.engine.close()
      } catch (t: Throwable) {
        Log.w(TAG, "engine close failed: ${t.message}")
      }
    }
  }

  // ---- internals ----------------------------------------------------------------------

  private fun newConversation(
    instance: Instance,
    options: ReadableMap,
    systemInstruction: String?,
  ): Conversation {
    val useNpu = instance.engine.engineConfig.backend is Backend.NPU
    val sampler =
      if (useNpu) {
        // The NPU path owns its sampling; a sampler config makes it fall back to CPU.
        null
      } else {
        SamplerConfig(
          topK = intOpt(options, "topK") ?: 40,
          topP = doubleOpt(options, "topP") ?: 0.95,
          temperature = doubleOpt(options, "temperature") ?: 0.8,
        )
      }
    return instance.engine.createConversation(
      ConversationConfig(
        systemInstruction = systemInstruction?.let { Contents.of(it) },
        initialMessages = emptyList(),
        tools = emptyList(),
        samplerConfig = sampler,
      )
    )
  }

  private fun resolveCompletion(
    promise: Promise,
    settled: AtomicBoolean,
    text: String,
    tokens: Int,
    started: Long,
  ) {
    if (!settled.compareAndSet(false, true)) return
    try {
      promise.resolve(
        Arguments.createMap().apply {
          putString("text", text)
          putInt("tokensGenerated", tokens)
          putInt("elapsedMs", (System.currentTimeMillis() - started).toInt())
          putBoolean("stopped", true)
        }
      )
    } catch (e: IllegalStateException) {
      Log.w(TAG, "promise already settled")
    }
  }

  private fun emitToken(handle: Long, piece: String, full: String) {
    val payload: WritableMap =
      Arguments.createMap().apply {
        putDouble("handle", handle.toDouble())
        putString("token", piece)
        putString("text", full)
      }
    try {
      reactApplicationContext
        .getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
        .emit(EVENT_TOKEN, payload)
    } catch (t: Throwable) {
      Log.w(TAG, "token emit failed: ${t.message}")
    }
  }

  private fun infoMap(
    path: String,
    backend: String,
    npuAvailable: Boolean,
    nativeLibraryDir: String,
    reason: String?,
  ): WritableMap =
    Arguments.createMap().apply {
      putString("path", path)
      putString("backend", backend)
      putBoolean("npuAvailable", npuAvailable)
      putString("nativeLibraryDir", nativeLibraryDir)
      if (reason != null) putString("reason", reason)
    }

  private fun backendName(backend: Backend): String =
    when (backend) {
      is Backend.NPU -> BACKEND_NPU
      is Backend.GPU -> BACKEND_GPU
      else -> BACKEND_CPU
    }

  private fun intOpt(map: ReadableMap, key: String): Int? =
    if (map.hasKey(key) && !map.isNull(key)) map.getInt(key) else null

  private fun doubleOpt(map: ReadableMap, key: String): Double? =
    if (map.hasKey(key) && !map.isNull(key)) map.getDouble(key) else null

  companion object {
    private const val TAG = "LitertLm"
    const val EVENT_TOKEN = "LitertLmToken"
    private const val LITERTLM_EXT = ".litertlm"
    private const val BACKEND_NPU = "npu"
    private const val BACKEND_GPU = "gpu"
    private const val BACKEND_CPU = "cpu"
    private const val E_ARGS = "E_LITERT_ARGS"
    private const val E_FORMAT = "E_LITERT_FORMAT"
    private const val E_LOAD = "E_LITERT_LOAD"
    private const val E_GEN = "E_LITERT_GENERATE"
    private const val E_HANDLE = "E_LITERT_HANDLE"
  }
}
