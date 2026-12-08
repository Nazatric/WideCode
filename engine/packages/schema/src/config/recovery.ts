export * as ConfigRecovery from "./recovery.js"

import { Recovery } from "../recovery.js"

/**
 * The `recovery` block of the OpenCode config. `recovery.policy` in `@opencode/schema/recovery` is the wire shape; this
 * module owns the effective defaults and the merge that turns a partial policy into a complete one.
 */
export const Info = Recovery.Policy

export const Defaults: Recovery.ResolvedPolicy = {
  enabled: true,
  fallbackChains: {},
  // A provider asking for more than 30s is served by failing over rather than by holding the session hostage.
  fastFallbackThresholdMs: 30_000,
  maxAttemptsPerTarget: { rateLimit: 5, outage: 3, network: 6, auth: 1 },
  maxElapsedMsPerStep: 180_000,
  circuitBreaker: { failureThreshold: 3, openDurationMs: 300_000, halfOpenMaxProbes: 1 },
  autoResumeOnRestartTtlMs: 900_000,
  preferLocalOnOffline: true,
  pinFallbackForSession: false,
  chunkTimeoutMs: 45_000,
}

/** Merges a user policy over the defaults, one nested struct at a time. */
export function resolve(policy: Recovery.Policy | undefined): Recovery.ResolvedPolicy {
  const merged = { ...Defaults, ...defined(policy ?? {}) } as Recovery.ResolvedPolicy
  return {
    ...merged,
    fallbackChains: { ...Defaults.fallbackChains, ...(policy?.fallbackChains ?? {}) },
    maxAttemptsPerTarget: { ...Defaults.maxAttemptsPerTarget, ...defined(policy?.maxAttemptsPerTarget ?? {}) },
    circuitBreaker: { ...Defaults.circuitBreaker, ...defined(policy?.circuitBreaker ?? {}) },
  }
}

/** Drops keys whose value is `undefined`, so a sparse config never erases a default. */
function defined<T extends object>(value: T): Partial<T> {
  return Object.fromEntries(Object.entries(value).filter(([, item]) => item !== undefined)) as Partial<T>
}
