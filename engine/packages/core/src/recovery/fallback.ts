export * as RecoveryFallback from "./fallback.js"

import type { RecoveryFallbackCandidate } from "@opencode/plugin/effect/recovery"
import { Recovery } from "@opencode/schema/recovery"
import { Effect } from "effect"

/**
 * Fallback selection and cross-provider history sanitation.
 *
 * The resolver is deliberately capability-aware: a chain entry is only usable when the model can still do what the step
 * needs (tool calling, the modalities already in the conversation, and a context window that fits the prompt). The
 * history sanitizer exists because a conversation that started on one provider carries provider-private blocks that a
 * different provider rejects outright.
 */

export const Modal = ["text", "image", "pdf", "audio", "video"] as const
export type Modality = (typeof Modal)[number]

export interface ModelCapability {
  readonly tools: boolean
  readonly modalities: ReadonlyArray<Modality>
  /** Total context window in tokens. */
  readonly contextLimit: number
  /** Served from the device itself (Ollama, vLLM, llama.cpp on loopback), so it works offline. */
  readonly local: boolean
}

export type CapabilityLookup = (target: Recovery.Target) => Effect.Effect<ModelCapability | undefined>

export interface Requirement {
  /** The agent has tools, so the target must support tool calling. */
  readonly tools: boolean
  /** Modalities already present in the conversation (image/PDF attachments). */
  readonly modalities: ReadonlyArray<Modality>
  /** Estimated prompt tokens; the target must fit them. */
  readonly estimatedPromptTokens: number
}

export interface ResolveInput {
  readonly policy: Recovery.ResolvedPolicy
  readonly current: Recovery.Target
  readonly visited: ReadonlyArray<Recovery.Target>
  readonly requirement: Requirement
  readonly networkOnline: boolean
  /** Capability lookup; when a target's capabilities are unknown the entry is skipped rather than risked. */
  readonly capabilities: CapabilityLookup
  /** Whether the target may be attempted now (circuit breaker and cooldown). */
  readonly allow: (targetKey: string) => Effect.Effect<boolean>
}

/**
 * Every chain that applies to the current model, most specific first: the exact `provider/model` chain, then a
 * `provider/*`, then `*`. `priority` orders within one chain; ties keep the configured order.
 */
export const chainsFor = (policy: Recovery.ResolvedPolicy, current: Recovery.Target) => {
  const keys = [`${current.providerID}/${current.modelID}`, `${current.providerID}/*`, "*"]
  const seen = new Set<string>()
  const entries: Recovery.FallbackTarget[] = []
  for (const key of keys) {
    for (const entry of policy.fallbackChains[key] ?? []) {
      const id = Recovery.targetKey(entry)
      if (seen.has(id)) continue
      seen.add(id)
      entries.push(entry)
    }
  }
  return entries
    .map((entry, index) => ({ entry, index }))
    .sort((a, b) => (a.entry.priority ?? 0) - (b.entry.priority ?? 0) || a.index - b.index)
    .map(({ entry }) => entry)
}

/** Why a candidate was rejected; returned so the API and tests can explain a skip instead of silently dropping it. */
export const rejection = (capability: ModelCapability | undefined, requirement: Requirement) => {
  if (capability === undefined) return "unknown-capabilities"
  if (requirement.tools && !capability.tools) return "missing-tools"
  const missing = requirement.modalities.filter((modality) => !capability.modalities.includes(modality))
  if (missing.length > 0) return `missing-modality:${missing.join(",")}`
  if (capability.contextLimit < requirement.estimatedPromptTokens) return "context-too-small"
  return undefined
}

/**
 * Walks the applicable chains, skipping targets already visited for this step, targets whose breaker is open or
 * cooling down, and targets that fail the capability gate. While the device is offline and the policy prefers local
 * models, only loopback providers are considered, so an outage of the mobile network does not end the session.
 */
const targetOf = (entry: Recovery.FallbackTarget): Recovery.Target => ({
  providerID: entry.providerID,
  modelID: entry.modelID,
  ...(entry.accountID === undefined ? {} : { accountID: entry.accountID }),
})

/**
 * Every candidate in chain order with the reason it cannot be used, for callers that have to explain themselves — the
 * `recovery.beforeFallback` hook and the API. `undefined` means the target is usable.
 */
export const candidates = (input: ResolveInput) =>
  Effect.gen(function* () {
    const visited = new Set(input.visited.map((target) => Recovery.targetKey(target)))
    const localOnly = !input.networkOnline && input.policy.preferLocalOnOffline
    const result: RecoveryFallbackCandidate[] = []
    for (const entry of chainsFor(input.policy, input.current)) {
      const target = targetOf(entry)
      const key = Recovery.targetKey(target)
      const capability = yield* input.capabilities(target)
      const skipped =
        visited.has(key) || key === Recovery.targetKey(input.current)
          ? "visited"
          : !(yield* input.allow(key))
            ? "cooldown"
            : localOnly && capability !== undefined && !capability.local
              ? "not-local"
              : rejection(capability, input.requirement)
      result.push(skipped === undefined ? { target } : { target, skipped })
    }
    return result
  })

export const resolve = (input: ResolveInput) =>
  Effect.map(candidates(input), (all) => all.find((candidate) => candidate.skipped === undefined)?.target)

/**
 * Makes a conversation portable to `to`. Provider-private blocks are removed, and tool-call ids are rewritten to
 * `to`'s accepted shape while every tool call keeps its result (and every result keeps its call), because a provider
 * rejects a history with a dangling half of a pair.
 */
export interface SanitizeResult<A> {
  readonly messages: A
  /** Human-readable notes about what was dropped, for the recovery event and the logs. */
  readonly removed: ReadonlyArray<string>
}

const TOOL_ID_LIMITS: Record<string, number> = { anthropic: 64, openai: 40, google: 64, default: 64 }
const SAFE_TOOL_ID = /[^A-Za-z0-9_-]/g

/** Normalizes a tool-call id to the target provider's character set and length. */
export const normalizeToolCallID = (id: string, providerID: string) => {
  const limit = TOOL_ID_LIMITS[providerID] ?? TOOL_ID_LIMITS.default
  const cleaned = id.replace(SAFE_TOOL_ID, "_")
  if (cleaned.length <= limit) return cleaned
  // Keep a stable suffix so two ids that share a prefix stay distinct.
  return `${cleaned.slice(0, limit - 9)}_${cleaned.slice(-8)}`
}

// Providers echo their own reasoning back with a signature only they can verify. Sending it elsewhere is a 400.
const PRIVATE_SIGNATURE_KEYS = ["signature", "thinking_signature", "reasoning_signature", "encrypted_content"]
// OpenAI's Responses API can reference a stored item that only OpenAI has.
const ITEM_REFERENCE_TYPES = new Set(["item_reference", "item-reference"])

type Json = unknown

const isRecord = (value: Json): value is Record<string, Json> =>
  typeof value === "object" && value !== null && !Array.isArray(value)

const CALL_BLOCK_TYPES = new Set(["tool_use", "function_call", "tool_call", "custom_tool_call"])
const RESULT_BLOCK_TYPES = new Set(["tool_result", "function_call_output", "custom_tool_call_output"])

const toolIDOf = (value: Record<string, Json>): string | undefined => {
  const direct = value.tool_call_id ?? value.toolCallID ?? value.call_id ?? value.callID ?? value.tool_use_id
  if (typeof direct === "string") return direct
  // The call and result halves carry their id in `id` on some provider shapes.
  if (typeof value.id === "string" && (CALL_BLOCK_TYPES.has(String(value.type)) || RESULT_BLOCK_TYPES.has(String(value.type))))
    return value.id
  return undefined
}

/**
 * Rewrites a history for `to`. `to`'s provider id decides the tool-id shape; `providerChanged` decides whether
 * provider-private thinking blocks are stripped (they are only portable to the provider that minted them).
 */
export function sanitizeHistoryForTarget<A>(input: {
  readonly messages: A
  readonly fromProviderID: string
  readonly toProviderID: string
}): SanitizeResult<A> {
  const removed: Array<string> = []
  const providerChanged = input.fromProviderID !== input.toProviderID
  const ids = new Map<string, string>()
  const remap = (id: string) => {
    const existing = ids.get(id)
    if (existing !== undefined) return existing
    const next = normalizeToolCallID(id, input.toProviderID)
    ids.set(id, next)
    return next
  }

  const walk = (value: Json): Json => {
    if (Array.isArray(value)) {
      const next: Json[] = []
      for (const item of value) {
        if (providerChanged && isRecord(item) && typeof item.type === "string" && ITEM_REFERENCE_TYPES.has(item.type)) {
          removed.push(`item_reference:${String(item.id ?? "unknown")}`)
          continue
        }
        next.push(walk(item))
      }
      return next
    }
    if (!isRecord(value)) return value

    if (providerChanged && (value.type === "thinking" || value.type === "redacted_thinking")) {
      removed.push(`thinking:${input.fromProviderID}`)
      return undefined
    }

    const copy: Record<string, Json> = {}
    const id = toolIDOf(value)
    for (const [key, item] of Object.entries(value)) {
      if (providerChanged && PRIVATE_SIGNATURE_KEYS.includes(key)) {
        removed.push(`signature:${key}`)
        continue
      }
      if (key === "content" && Array.isArray(item)) {
        // Reasoning blocks live inside content arrays on Anthropic; filter there too.
        const blocks = (walk(item) as Json[]).filter((block) => block !== undefined)
        copy[key] = blocks
        continue
      }
      copy[key] = walk(item)
    }
    if (id !== undefined) {
      // Rewrite every alias the block uses, so a call and its result keep pointing at each other.
      const next = remap(id)
      for (const key of ["tool_call_id", "toolCallID", "call_id", "callID", "tool_use_id", "id"]) {
        if (copy[key] === id) copy[key] = next
      }
    }
    return copy
  }

  const messages = walk(input.messages) as A
  return { messages, removed }
}
