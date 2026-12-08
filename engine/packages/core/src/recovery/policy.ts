export * as RecoveryPolicyState from "./policy.js"

import { Recovery } from "@opencode/schema/recovery"
import { ConfigRecovery } from "@opencode/schema/config/recovery"
import { Context, Effect, Layer, Ref } from "effect"
import { makeGlobalNode } from "@opencode/util/effect/app-node"
import type { ModelCapability } from "./fallback.js"

/**
 * The live recovery policy plus the model-capability table the fallback gate reads.
 *
 * The policy comes from the `recovery` config block, and the app can replace it at runtime through
 * `PUT /api/recovery/policy`. Capabilities are registered by the model catalog: a target the catalog has not described
 * is treated as unknown, and unknown targets are skipped rather than attempted blind.
 */
export interface Interface {
  readonly get: Effect.Effect<Recovery.ResolvedPolicy>
  readonly update: (policy: Recovery.Policy) => Effect.Effect<Recovery.ResolvedPolicy>
  readonly capabilitiesFor: (target: Recovery.Target) => Effect.Effect<ModelCapability | undefined>
  readonly registerCapabilities: (target: Recovery.Target, capability: ModelCapability) => Effect.Effect<void>
  /** Convenience for the fallback resolver, which takes a lookup function. */
  readonly capabilities: (target: Recovery.Target) => Effect.Effect<ModelCapability | undefined>
}

export class Service extends Context.Service<Service, Interface>()("@opencode/RecoveryPolicy") {}

export const layer = (initial: Recovery.Policy | undefined) =>
  Layer.effect(
    Service,
    Effect.gen(function* () {
      const policy = yield* Ref.make(ConfigRecovery.resolve(initial))
      const capabilities = yield* Ref.make(new Map<string, ModelCapability>())
      const capabilitiesFor = (target: Recovery.Target) =>
        Effect.map(Ref.get(capabilities), (current) => current.get(Recovery.targetKey(target)))
      return Service.of({
        get: Ref.get(policy),
        update: Effect.fn("RecoveryPolicy.update")(function* (next) {
          const resolved = ConfigRecovery.resolve(next)
          yield* Ref.set(policy, resolved)
          return resolved
        }),
        capabilitiesFor,
        capabilities: capabilitiesFor,
        registerCapabilities: (target, capability) =>
          Ref.update(capabilities, (current) =>
            new Map(current).set(Recovery.targetKey(target), capability),
          ),
      })
    }),
  )

export const node = makeGlobalNode({ service: Service, layer: layer(undefined), deps: [] })
