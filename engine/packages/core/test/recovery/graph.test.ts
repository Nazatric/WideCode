import { describe, expect, it } from "bun:test"
import type { Instance } from "@opencode/core/instance"
import type { Recovery } from "@opencode/core/recovery"
import type { RecoveryOrchestrator } from "@opencode/core/recovery/orchestrator"
import type { RecoveryPolicyState } from "@opencode/core/recovery/policy"

/**
 * The session runner resolves these from its own (Location) context with `Effect.serviceOption`, so the recovery engine
 * only takes part in a step when its nodes are part of the instance graph. `Recovery.node` is what pulls the rest in;
 * this file is the type-level guard that it stays listed in `instance.ts`, because `serviceOption` would silently fall
 * back to the old retry behavior if it did not.
 */
type Assert<T extends true> = T
type InInstanceGraph<Service> = Assert<[Service] extends [Instance.Services] ? true : false>

type RecoveryFacade = InInstanceGraph<Recovery.Service>
type RecoveryPolicy = InInstanceGraph<RecoveryPolicyState.Service>
type RecoveryLoop = InInstanceGraph<RecoveryOrchestrator.Service>

describe("recovery is part of every Location's graph", () => {
  it("is reachable from a step's context", () => {
    // The three assertions above are checked by the compiler; this keeps the file a test rather than a stray module.
    const asserted: [RecoveryFacade, RecoveryPolicy, RecoveryLoop] = [true, true, true]
    expect(asserted).toEqual([true, true, true])
  })
})
