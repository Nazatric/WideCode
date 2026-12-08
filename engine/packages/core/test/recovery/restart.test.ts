import { describe, expect } from "bun:test"
import fs from "node:fs/promises"
import os from "node:os"
import path from "node:path"
import { Clock, Effect, Layer, Ref } from "effect"
import { Database } from "../../src/database/database.js"
import { Global } from "@opencode/util/global"
import { ConfigRecovery } from "@opencode/schema/config/recovery.js"
import { Recovery } from "@opencode/schema/recovery"
import { RecoveryHealth } from "../../src/recovery/health.js"
import { RecoveryNetwork } from "../../src/recovery/network.js"
import { RecoveryPolicyState } from "../../src/recovery/policy.js"
import { RecoveryReconcile } from "../../src/recovery/reconcile.js"
import { RecoveryStore } from "../../src/recovery/store.js"
import { it } from "../lib/effect.js"

/**
 * A real file database, so "the Android process was killed" is a new layer over the same file rather than a cleared
 * in-memory map. This is the case that matters on-device: an LMK kill between the failure and the retry.
 */
const fileDatabase = async () => {
  const directory = await fs.mkdtemp(path.join(os.tmpdir(), "widecode-recovery-"))
  return { directory, file: path.join(directory, "opencode.db") }
}

// Migrations read Global (the legacy credential import), so a file database is provided with an empty one.
const emptyGlobal = Layer.succeed(Global.Service, Global.make())
const databaseLayer = (file: string) => Database.layer({ path: file }).pipe(Layer.provide(emptyGlobal))
const storeLayer = (file: string) => RecoveryStore.layer.pipe(Layer.provide(databaseLayer(file)))

const state = (overrides: Partial<Recovery.SessionState> = {}): Recovery.SessionState => ({
  sessionID: "ses_kill",
  stepID: "step_kill",
  originalModelRef: { providerID: "anthropic", modelID: "claude" },
  activeModelRef: { providerID: "google", modelID: "gemini" },
  phase: "WAITING_RETRY",
  attempt: 3,
  nextWakeAtMs: Date.now() + 60_000,
  visitedTargets: [{ providerID: "anthropic", modelID: "claude" }],
  updatedAtMs: Date.now(),
  ...overrides,
})

describe("durable recovery state across a process kill", () => {
  it.live("persists the step, its visited targets, and the tool journal", () =>
    Effect.gen(function* () {
      const { directory, file } = yield* Effect.promise(fileDatabase)
      const written = yield* Effect.gen(function* () {
        const store = yield* RecoveryStore.Service
        yield* store.putSession(state())
        yield* store.recordTool({ sessionID: "ses_kill", stepID: "step_kill", toolCallID: "call_done" })
        yield* store.putHealth({
          targetKey: "anthropic/claude:",
          circuitState: "OPEN",
          consecutiveFailures: 3,
          cooldownUntilMs: Date.now() + 600_000,
          lastFailureClass: "QUOTA_WINDOW_EXHAUSTED",
          lastErrorSummary: "weekly limit",
          updatedAtMs: Date.now(),
        })
        return true
      }).pipe(Effect.provide(storeLayer(file)), Effect.scoped)

      expect(written).toBe(true)

      // Second boot: a brand-new layer over the same file, exactly like a restarted server.
      const reopened = yield* Effect.gen(function* () {
        const store = yield* RecoveryStore.Service
        return {
          session: yield* store.getSession("ses_kill"),
          tool: yield* store.toolCompleted({ sessionID: "ses_kill", stepID: "step_kill", toolCallID: "call_done" }),
          health: yield* store.getHealth("anthropic/claude:"),
        }
      }).pipe(Effect.provide(storeLayer(file)), Effect.scoped)

      expect(reopened.session).toMatchObject({
        sessionID: "ses_kill",
        stepID: "step_kill",
        phase: "WAITING_RETRY",
        attempt: 3,
      })
      expect(reopened.session?.visitedTargets).toEqual([{ providerID: "anthropic", modelID: "claude" }])
      // The completed tool call is durable, so the resumed step must not run it again.
      expect(reopened.tool).toBe(true)
      expect(reopened.health).toMatchObject({
        circuitState: "OPEN",
        consecutiveFailures: 3,
        lastFailureClass: "QUOTA_WINDOW_EXHAUSTED",
      })

      yield* Effect.promise(() => fs.rm(directory, { recursive: true, force: true }))
    }),
  )

  it.live("reconcileOnBoot resumes an unfinished step within the TTL", () =>
    Effect.gen(function* () {
      const { directory, file } = yield* Effect.promise(fileDatabase)
      const database = Layer.mergeAll(databaseLayer(file), emptyGlobal)
      const resumed = yield* Ref.make<Array<string>>([])
      const reconcileLayer = RecoveryReconcile
        .layer({ resume: (row) => Ref.update(resumed, (current) => [...current, row.sessionID]) })
        .pipe(
          Layer.provide(RecoveryStore.layer),
          Layer.provide(RecoveryPolicyState.layer(undefined)),
          Layer.provide(RecoveryNetwork.layer()),
          Layer.provide(database),
        )

      const result = yield* Effect.gen(function* () {
        const store = yield* RecoveryStore.Service
        // Written by the "previous process": a step paused mid-backoff one second ago.
        yield* store.putSession(state({ nextWakeAtMs: undefined, updatedAtMs: Date.now() }))
        const reconciler = yield* RecoveryReconcile.Service
        return yield* reconciler.reconcileOnBoot()
      }).pipe(Effect.provide(Layer.mergeAll(reconcileLayer, RecoveryStore.layer.pipe(Layer.provide(database)))), Effect.scoped)

      expect(result.resumed.map((entry) => entry.sessionID)).toEqual(["ses_kill"])
      expect(result.expired).toEqual([])
      expect(yield* Ref.get(resumed)).toEqual(["ses_kill"])
      yield* Effect.promise(() => fs.rm(directory, { recursive: true, force: true }))
    }),
  )

  it.live("reconcileOnBoot parks a step that needs a human instead of retrying it", () =>
    Effect.gen(function* () {
      const { directory, file } = yield* Effect.promise(fileDatabase)
      const database = Layer.mergeAll(databaseLayer(file), emptyGlobal)
      const layer = Layer.mergeAll(
        RecoveryReconcile.layer().pipe(
          Layer.provide(RecoveryStore.layer),
          Layer.provide(RecoveryPolicyState.layer(undefined)),
          Layer.provide(RecoveryNetwork.layer()),
          Layer.provide(database),
        ),
        RecoveryStore.layer.pipe(Layer.provide(database)),
      )
      const result = yield* Effect.gen(function* () {
        const store = yield* RecoveryStore.Service
        yield* store.putSession(state({ phase: "PAUSED_NEEDS_USER" }))
        const reconciler = yield* RecoveryReconcile.Service
        return yield* reconciler.reconcileOnBoot()
      }).pipe(Effect.provide(layer), Effect.scoped)
      expect(result.paused.map((entry) => entry.sessionID)).toEqual(["ses_kill"])
      expect(result.resumed).toEqual([])
      yield* Effect.promise(() => fs.rm(directory, { recursive: true, force: true }))
    }),
  )

  it.live("reconcileOnBoot expires a step older than the TTL", () =>
    Effect.gen(function* () {
      const { directory, file } = yield* Effect.promise(fileDatabase)
      const database = Layer.mergeAll(databaseLayer(file), emptyGlobal)
      const layer = Layer.mergeAll(
        RecoveryReconcile.layer().pipe(
          Layer.provide(RecoveryStore.layer),
          Layer.provide(RecoveryPolicyState.layer({ autoResumeOnRestartTtlMs: 1_000 })),
          Layer.provide(RecoveryNetwork.layer()),
          Layer.provide(database),
        ),
        RecoveryStore.layer.pipe(Layer.provide(database)),
      )
      const result = yield* Effect.gen(function* () {
        const store = yield* RecoveryStore.Service
        const now = yield* Clock.currentTimeMillis
        yield* store.putSession(state({ updatedAtMs: now - 60_000, nextWakeAtMs: undefined }))
        const reconciler = yield* RecoveryReconcile.Service
        return yield* reconciler.reconcileOnBoot()
      }).pipe(Effect.provide(layer), Effect.scoped)
      expect(result.expired.map((entry) => entry.sessionID)).toEqual(["ses_kill"])
      expect(result.resumed).toEqual([])
      yield* Effect.promise(() => fs.rm(directory, { recursive: true, force: true }))
    }),
  )
})

describe("recovery policy defaults", () => {
  it.effect("resolves every documented default", () =>
    Effect.sync(() => {
      const resolved = ConfigRecovery.resolve({})
      expect(resolved).toMatchObject({
        enabled: true,
        fastFallbackThresholdMs: 30_000,
        maxAttemptsPerTarget: { rateLimit: 5, outage: 3, network: 6, auth: 1 },
        maxElapsedMsPerStep: 180_000,
        circuitBreaker: { failureThreshold: 3, openDurationMs: 300_000, halfOpenMaxProbes: 1 },
        autoResumeOnRestartTtlMs: 900_000,
        preferLocalOnOffline: true,
        pinFallbackForSession: false,
        chunkTimeoutMs: 45_000,
      })
    }),
  )

  it.effect("merges a partial config over the defaults without erasing them", () =>
    Effect.sync(() => {
      const resolved = ConfigRecovery.resolve({
        maxAttemptsPerTarget: { outage: 9 },
        circuitBreaker: { openDurationMs: 1_000 },
        fallbackChains: { "*": [{ providerID: "google", modelID: "gemini" }] },
      })
      expect(resolved.maxAttemptsPerTarget).toEqual({ rateLimit: 5, outage: 9, network: 6, auth: 1 })
      expect(resolved.circuitBreaker).toEqual({ failureThreshold: 3, openDurationMs: 1_000, halfOpenMaxProbes: 1 })
      expect(resolved.fallbackChains["*"]).toHaveLength(1)
    }),
  )

  it.effect("health reads the shared store so every session sees one cooldown", () =>
    Effect.gen(function* () {
      const { directory, file } = yield* Effect.promise(fileDatabase)
      const database = Layer.mergeAll(databaseLayer(file), emptyGlobal)
      const layer = Layer.mergeAll(
        RecoveryHealth.layer().pipe(Layer.provide(RecoveryStore.layer), Layer.provide(database)),
        RecoveryStore.layer.pipe(Layer.provide(database)),
      )
      yield* Effect.gen(function* () {
        const health = yield* RecoveryHealth.Service
        yield* health.recordFailure({
          target: { providerID: "anthropic", modelID: "claude" },
          failure: {
            failureClass: "QUOTA_WINDOW_EXHAUSTED",
            action: "failover",
            message: "weekly limit",
            resetAtMs: Date.now() + 600_000,
          },
        })
      }).pipe(Effect.provide(layer), Effect.scoped)
      // A different "session" (fresh layer, same database) skips the cooled-down target.
      const allowed = yield* Effect.gen(function* () {
        const health = yield* RecoveryHealth.Service
        return yield* health.allow("anthropic/claude:")
      }).pipe(Effect.provide(layer), Effect.scoped)
      expect(allowed).toBe(false)
      yield* Effect.promise(() => fs.rm(directory, { recursive: true, force: true }))
    }),
  )
})
