import {DeviceEventEmitter} from 'react-native';
import type {
  CompletionParams as LlamaRNCompletionParams,
  LlamaContext,
  NativeCompletionResult,
  RNLlamaMessagePart,
  TokenData,
} from 'llama.rn';
import NativeLitertLm, {
  LitertLmBackend,
  LitertLmModelInfo,
} from '../specs/NativeLitertLm';

export const LITERTLM_EVENT_TOKEN = 'LitertLmToken';

export interface LitertLmLoadParams {
  modelPath: string;
  backend?: LitertLmBackend;
  maxNumTokens?: number;
  systemInstruction?: string;
  temperature?: number;
  topK?: number;
  topP?: number;
}

type TokenPayload = {handle: number; token: string; text: string};

const messageText = (content: string | RNLlamaMessagePart[] | undefined) =>
  typeof content === 'string'
    ? content.trim()
    : (content ?? [])
        .filter(part => part.type === 'text')
        .map(part => part.text ?? '')
        .join('')
        .trim();

/**
 * Engine adapter for `.litertlm` models on the LiteRT-LM runtime.
 *
 * Structurally compatible with the subset of llama.rn's `LlamaContext` that
 * ModelStore drives (`completion`, `release`, `model`), so the chat path is engine
 * agnostic.
 *
 * Unlike llama.rn, the LiteRT-LM `Conversation` is stateful: it owns the KV cache and
 * applies the model's own chat template to raw user text. Each `completion` therefore
 * sends only the newest user message; the app's formatted prompt is not forwarded.
 */
export class LitertLmContext {
  // Native engine handle; stands in for llama.rn's context id in caches and logs.
  readonly id: number;
  private handle: number;
  private info: LitertLmModelInfo;
  private subscription?: {remove: () => void};
  private systemInstruction?: string;
  private generation = 0;

  // llama.rn parity: ModelStore reads model.size / nParams / desc for display.
  readonly model: {
    size: number;
    nParams: number;
    desc: string;
    metadata: Record<string, string>;
  };

  constructor(handle: number, info: LitertLmModelInfo, fileSize: number) {
    this.handle = handle;
    this.id = handle;
    this.info = info;
    this.model = {
      size: fileSize,
      nParams: 0,
      desc: `${info.backend.toUpperCase()} (LiteRT-LM)`,
      metadata: {},
    };
  }

  get backend(): LitertLmBackend {
    return this.info.backend;
  }

  get npuActive(): boolean {
    return this.info.backend === 'npu';
  }

  /**
   * Streams one assistant turn. `params.messages` carries the system message and the
   * current user message (see ModelStore.runCompletion); only those are used.
   */
  completion = (
    params: LlamaRNCompletionParams,
    onToken?: (data: TokenData) => void,
  ): Promise<NativeCompletionResult> => {
    const messages = params.messages ?? [];
    const system = messages.find(m => m.role === 'system');
    const user = [...messages].reverse().find(m => m.role === 'user');
    const systemText = messageText(system?.content) || undefined;
    const prompt = messageText(user?.content);
    if (!prompt) {
      return Promise.reject(
        new Error('LitertLm: completion has no user message'),
      );
    }

    // A changed system instruction invalidates the cached conversation state.
    if (systemText !== this.systemInstruction) {
      this.systemInstruction = systemText;
      return NativeLitertLm.reset(this.handle, {
        systemInstruction: systemText,
      }).then(() => this.runGeneration(prompt, params, onToken));
    }
    return this.runGeneration(prompt, params, onToken);
  };

  private runGeneration(
    prompt: string,
    params: LlamaRNCompletionParams,
    onToken?: (data: TokenData) => void,
  ): Promise<NativeCompletionResult> {
    const generation = ++this.generation;
    const handle = this.handle;
    this.subscription?.remove();
    this.subscription = DeviceEventEmitter.addListener(
      LITERTLM_EVENT_TOKEN,
      (payload: TokenPayload) => {
        if (payload.handle === handle && payload.token) {
          onToken?.({token: payload.token});
        }
      },
    );

    return new Promise<NativeCompletionResult>((resolve, reject) => {
      NativeLitertLm.generate(handle, {
        prompt,
        stopTokens: params.stop,
        maxTokens: params.n_predict,
      })
        .then(result => {
          if (generation === this.generation) {
            this.subscription?.remove();
          }
          const elapsedMs = Math.max(result.elapsedMs, 1);
          const predicted = result.tokensGenerated;
          resolve({
            text: result.text,
            content: result.text,
            tokens_predicted: predicted,
            stopped_eos: true,
            interrupted: !result.stopped,
            timings: {
              predicted_n: predicted,
              predicted_ms: elapsedMs,
              predicted_per_token_ms: elapsedMs / Math.max(predicted, 1),
              predicted_per_second: (predicted * 1000) / elapsedMs,
            },
          } as NativeCompletionResult);
        })
        .catch(error => {
          if (generation === this.generation) {
            this.subscription?.remove();
          }
          reject(error);
        });
    });
  }

  stopCompletion(): Promise<void> {
    NativeLitertLm.cancel(this.handle);
    return Promise.resolve();
  }

  release(): Promise<void> {
    this.generation++;
    this.subscription?.remove();
    this.subscription = undefined;
    NativeLitertLm.release(this.handle);
    return Promise.resolve();
  }
}

export async function probeLitertLm(
  modelPath: string,
  backend: LitertLmBackend = 'npu',
): Promise<LitertLmModelInfo> {
  return NativeLitertLm.probe(modelPath, backend);
}

/**
 * Loads a `.litertlm` bundle and returns a context the chat path can drive.
 * `fileSize` is passed in by the caller (the app already knows it from the model list).
 */
export async function initLitertLm(
  params: LitertLmLoadParams,
  fileSize: number,
): Promise<LitertLmContext> {
  const result = await NativeLitertLm.load(params);
  return new LitertLmContext(result.handle, result.info, fileSize);
}

/**
 * Structural capability checks for llama.rn-only features (the LiteRT-LM engine does
 * not provide them). Structural on purpose: they also hold under the Jest mock, where
 * `LlamaContext` is a factory rather than a class, and under hand-built test contexts.
 */
export const hasReleaseMultimodal = (
  context: LlamaContext | LitertLmContext | undefined | null,
): context is LlamaContext =>
  !!context &&
  typeof (context as Partial<LlamaContext>).releaseMultimodal === 'function';

export const hasGetFormattedChat = (
  context: LlamaContext | LitertLmContext | undefined | null,
): context is LlamaContext =>
  !!context &&
  typeof (context as Partial<LlamaContext>).getFormattedChat === 'function';

export const hasBench = (
  context: LlamaContext | LitertLmContext | undefined | null,
): context is LlamaContext =>
  !!context && typeof (context as Partial<LlamaContext>).bench === 'function';

/** Context type held by ModelStore: either local engine. */
export type LocalContext = LlamaContext | LitertLmContext;
