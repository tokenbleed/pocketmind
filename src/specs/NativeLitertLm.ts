import type {TurboModule} from 'react-native';
import {TurboModuleRegistry} from 'react-native';

// Engine backend for the LiteRT-LM runtime.
export type LitertLmBackend = 'cpu' | 'gpu' | 'npu';

export interface LitertLmModelInfo {
  // Absolute path the engine will open.
  path: string;
  // Backend that will actually be used after the capability check.
  backend: LitertLmBackend;
  // False when NPU was requested but the device/runtime cannot provide it.
  npuAvailable: boolean;
  // Vendor library directory handed to the NPU dispatch plugin.
  nativeLibraryDir: string;
  // Human readable reason when npuAvailable is false.
  reason?: string;
}

export interface LitertLmLoadOptions {
  modelPath: string;
  backend?: LitertLmBackend;
  // Maximum KV cache length in tokens; the runtime default applies when omitted.
  maxNumTokens?: number;
  systemInstruction?: string;
  temperature?: number;
  topK?: number;
  topP?: number;
}

export interface LitertLmResetOptions {
  systemInstruction?: string;
  temperature?: number;
  topK?: number;
  topP?: number;
}

export interface LitertLmCompletionParams {
  prompt: string;
  stopTokens?: string[];
  maxTokens?: number;
}

export interface LitertLmLoadResult {
  handle: number;
  info: LitertLmModelInfo;
}

export interface LitertLmToken {
  // Incremental text since the previous event.
  token: string;
}

export interface LitertLmCompletionResult {
  text: string;
  // Tokens emitted after the prompt was consumed.
  tokensGenerated: number;
  // Wall clock from request to final token, milliseconds.
  elapsedMs: number;
  stopped: boolean;
}

export interface Spec extends TurboModule {
  addListener(eventName: string): void;
  removeListeners(count: number): void;

  probe(
    modelPath: string,
    backend: LitertLmBackend,
  ): Promise<LitertLmModelInfo>;
  load(options: LitertLmLoadOptions): Promise<LitertLmLoadResult>;
  generate(
    handle: number,
    params: LitertLmCompletionParams,
  ): Promise<LitertLmCompletionResult>;
  // New conversation on the loaded engine (drops cached history, applies the
  // new system instruction). Resolves once the conversation is ready.
  reset(handle: number, options: LitertLmResetOptions): Promise<null>;
  cancel(handle: number): void;
  release(handle: number): void;
}

export default TurboModuleRegistry.getEnforcing<Spec>('NativeLitertLm');
