export * as RecoveryStore from "./store.js"

import { Recovery } from "@opencode/schema/recovery"
import { Clock, Context, Effect, Layer, Option, Schema } from "effect"
import { sql } from "drizzle-orm"
import { Database } from "../database/database.js"
import { makeGlobalNode } from "@opencode/util/effect/app-node"

/**
 * Durable recovery state. Everything here lives in OpenCode's own SQLite database, so an Android LMK kill or an OEM
 * process reaper cannot lose a session's place in a backoff, a cooldown, or a tool-call journal.
 *
 * `recovery_session_state` holds at most one row per session step; `provider_health_state` holds one row per target and
 * is shared by every session and subagent in the process; `recovery_tool_journal` is the idempotency ledger; and
 * `recovery_discarded_attempt` remembers partial streams that were thrown away so they are never replayed.
 */
const TABLE_SESSION = "recovery_session_state"
const TABLE_HEALTH = "provider_health_state"
const TABLE_TOOL = "recovery_tool_journal"
const TABLE_DISCARDED = "recovery_discarded_attempt"

const encodeTarget = Schema.encodeSync(Recovery.Target)
const decodeTarget = Schema.decodeUnknownSync(Recovery.Target)
const encodeFailure = Schema.encodeSync(Recovery.ClassifiedFailure)
const decodeFailure = Schema.decodeUnknownSync(Recovery.ClassifiedFailure)
const decodeState = Schema.decodeUnknownSync(Recovery.SessionState)
const decodeHealth = Schema.decodeUnknownSync(Recovery.ProviderHealthSnapshot)

export interface Interface {
  readonly migrations: Effect.Effect<void>
  readonly getSession: (sessionID: string) => Effect.Effect<Recovery.SessionState | undefined>
  readonly putSession: (state: Recovery.SessionState) => Effect.Effect<void>
  readonly deleteSession: (sessionID: string) => Effect.Effect<void>
  /** Steps left unfinished, oldest first, for the boot reconciler. */
  readonly unfinishedSessions: Effect.Effect<ReadonlyArray<Recovery.SessionState>>
  readonly getHealth: (targetKey: string) => Effect.Effect<Recovery.ProviderHealthSnapshot | undefined>
  readonly allHealth: Effect.Effect<ReadonlyArray<Recovery.ProviderHealthSnapshot>>
  readonly putHealth: (snapshot: Recovery.ProviderHealthSnapshot) => Effect.Effect<void>
  readonly deleteHealth: (targetKey?: string) => Effect.Effect<void>
  /** Whether this exact tool call already ran for this step, so it must never be run again. */
  readonly toolCompleted: (input: {
    readonly sessionID: string
    readonly stepID: string
    readonly toolCallID: string
  }) => Effect.Effect<boolean>
  readonly recordTool: (input: {
    readonly sessionID: string
    readonly stepID: string
    readonly toolCallID: string
  }) => Effect.Effect<void>
  readonly discardAttempt: (input: {
    readonly sessionID: string
    readonly stepID: string
    readonly attemptID: string
  }) => Effect.Effect<void>
  readonly discardedAttempts: (input: {
    readonly sessionID: string
    readonly stepID: string
  }) => Effect.Effect<ReadonlyArray<string>>
}

export class Service extends Context.Service<Service, Interface>()("@opencode/RecoveryStore") {}

type Row = Record<string, unknown>

const createTables = (db: Database.Interface["db"]) =>
  Effect.gen(function* () {
    // Idempotent migrations: the same statements run on every boot and on the existing user database.
    yield* run(db, sql`CREATE TABLE IF NOT EXISTS ${sql.identifier(TABLE_SESSION)} (
      session_id TEXT PRIMARY KEY NOT NULL,
      step_id TEXT NOT NULL,
      original_model_ref TEXT NOT NULL,
      active_model_ref TEXT NOT NULL,
      phase TEXT NOT NULL,
      attempt INTEGER NOT NULL,
      next_wake_at_ms INTEGER,
      visited_targets_json TEXT NOT NULL,
      last_error_json TEXT,
      updated_at_ms INTEGER NOT NULL
    )`)
    yield* run(db, sql`CREATE TABLE IF NOT EXISTS ${sql.identifier(TABLE_HEALTH)} (
      target_key TEXT PRIMARY KEY NOT NULL,
      circuit_state TEXT NOT NULL,
      consecutive_failures INTEGER NOT NULL,
      cooldown_until_ms INTEGER,
      last_failure_class TEXT,
      last_error_summary TEXT,
      updated_at_ms INTEGER NOT NULL
    )`)
    yield* run(db, sql`CREATE TABLE IF NOT EXISTS ${sql.identifier(TABLE_TOOL)} (
      session_id TEXT NOT NULL,
      step_id TEXT NOT NULL,
      tool_call_id TEXT NOT NULL,
      completed_at_ms INTEGER NOT NULL,
      PRIMARY KEY (session_id, step_id, tool_call_id)
    )`)
    yield* run(db, sql`CREATE TABLE IF NOT EXISTS ${sql.identifier(TABLE_DISCARDED)} (
      attempt_id TEXT PRIMARY KEY NOT NULL,
      session_id TEXT NOT NULL,
      step_id TEXT NOT NULL,
      discarded_at_ms INTEGER NOT NULL
    )`)
  })

/** Raw statements are storage failures we cannot act on, so they die rather than leak into the recovery API. */
const run = (db: Database.Interface["db"], query: Parameters<typeof db.run>[0]) => db.run(query).pipe(Effect.orDie)
const all = (db: Database.Interface["db"], query: Parameters<typeof db.all>[0]) =>
  db.all<Row>(query).pipe(Effect.orDie)

const str = (row: Row, key: string) => {
  const value = row[key]
  return value === null || value === undefined ? undefined : String(value)
}
const num = (row: Row, key: string) => {
  const value = row[key]
  return value === null || value === undefined ? undefined : Number(value)
}

const toState = (row: Row): Recovery.SessionState => {
  const next = num(row, "next_wake_at_ms")
  const last = str(row, "last_error_json")
  return decodeState({
    sessionID: str(row, "session_id"),
    stepID: str(row, "step_id"),
    originalModelRef: decodeTarget(JSON.parse(str(row, "original_model_ref") ?? "{}")),
    activeModelRef: decodeTarget(JSON.parse(str(row, "active_model_ref") ?? "{}")),
    phase: str(row, "phase"),
    attempt: num(row, "attempt") ?? 0,
    ...(next === undefined ? {} : { nextWakeAtMs: next }),
    visitedTargets: JSON.parse(str(row, "visited_targets_json") ?? "[]").map((entry: unknown) =>
      decodeTarget(entry),
    ),
    ...(last === undefined ? {} : { lastError: decodeFailure(JSON.parse(last)) }),
    updatedAtMs: num(row, "updated_at_ms") ?? 0,
  })
}

const toHealth = (row: Row): Recovery.ProviderHealthSnapshot => {
  const cooldown = num(row, "cooldown_until_ms")
  const lastFailure = str(row, "last_failure_class")
  const summary = str(row, "last_error_summary")
  return decodeHealth({
    targetKey: str(row, "target_key"),
    circuitState: str(row, "circuit_state"),
    consecutiveFailures: num(row, "consecutive_failures") ?? 0,
    ...(cooldown === undefined ? {} : { cooldownUntilMs: cooldown }),
    ...(lastFailure === undefined ? {} : { lastFailureClass: lastFailure }),
    ...(summary === undefined ? {} : { lastErrorSummary: summary }),
    updatedAtMs: num(row, "updated_at_ms") ?? 0,
  })
}

export const layer = Layer.effect(
  Service,
  Effect.gen(function* () {
    const { db } = yield* Database.Service
    const migrations = createTables(db)
    // The tables must exist before the first read, whichever call that is.
    yield* migrations

    return Service.of({
      migrations,
      getSession: Effect.fn("RecoveryStore.getSession")(function* (sessionID) {
        const rows = yield* all(db, sql`SELECT * FROM ${sql.identifier(TABLE_SESSION)} WHERE session_id = ${sessionID}`,
        )
        const row = rows[0]
        return row === undefined ? undefined : toState(row)
      }),
      putSession: Effect.fn("RecoveryStore.putSession")(function* (state) {
        const original = JSON.stringify(encodeTarget(state.originalModelRef))
        const active = JSON.stringify(encodeTarget(state.activeModelRef))
        const visited = JSON.stringify(state.visitedTargets.map((target) => encodeTarget(target)))
        const lastError = state.lastError === undefined ? null : JSON.stringify(encodeFailure(state.lastError))
        yield* run(db, sql`INSERT INTO ${sql.identifier(TABLE_SESSION)}
            (session_id, step_id, original_model_ref, active_model_ref, phase, attempt, next_wake_at_ms, visited_targets_json, last_error_json, updated_at_ms)
            VALUES (${state.sessionID}, ${state.stepID}, ${original}, ${active}, ${state.phase}, ${state.attempt}, ${state.nextWakeAtMs ?? null}, ${visited}, ${lastError}, ${state.updatedAtMs})
            ON CONFLICT(session_id) DO UPDATE SET
              step_id = excluded.step_id,
              original_model_ref = excluded.original_model_ref,
              active_model_ref = excluded.active_model_ref,
              phase = excluded.phase,
              attempt = excluded.attempt,
              next_wake_at_ms = excluded.next_wake_at_ms,
              visited_targets_json = excluded.visited_targets_json,
              last_error_json = excluded.last_error_json,
              updated_at_ms = excluded.updated_at_ms`,
        )
      }),
      deleteSession: (sessionID) =>
        run(db, sql`DELETE FROM ${sql.identifier(TABLE_SESSION)} WHERE session_id = ${sessionID}`),
      unfinishedSessions: Effect.gen(function* () {
        const rows = yield* all(db, sql`SELECT * FROM ${sql.identifier(TABLE_SESSION)} WHERE phase NOT IN ('RESOLVED', 'EXHAUSTED') ORDER BY updated_at_ms ASC`,
        )
        return rows.map(toState)
      }),
      getHealth: Effect.fn("RecoveryStore.getHealth")(function* (targetKey) {
        const rows = yield* all(db, sql`SELECT * FROM ${sql.identifier(TABLE_HEALTH)} WHERE target_key = ${targetKey}`,
        )
        const row = rows[0]
        return row === undefined ? undefined : toHealth(row)
      }),
      allHealth: Effect.gen(function* () {
        const rows = yield* all(db, sql`SELECT * FROM ${sql.identifier(TABLE_HEALTH)} ORDER BY target_key ASC`)
        return rows.map(toHealth)
      }),
      putHealth: Effect.fn("RecoveryStore.putHealth")(function* (snapshot) {
        yield* run(db, sql`INSERT INTO ${sql.identifier(TABLE_HEALTH)}
            (target_key, circuit_state, consecutive_failures, cooldown_until_ms, last_failure_class, last_error_summary, updated_at_ms)
            VALUES (${snapshot.targetKey}, ${snapshot.circuitState}, ${snapshot.consecutiveFailures}, ${snapshot.cooldownUntilMs ?? null}, ${snapshot.lastFailureClass ?? null}, ${snapshot.lastErrorSummary ?? null}, ${snapshot.updatedAtMs})
            ON CONFLICT(target_key) DO UPDATE SET
              circuit_state = excluded.circuit_state,
              consecutive_failures = excluded.consecutive_failures,
              cooldown_until_ms = excluded.cooldown_until_ms,
              last_failure_class = excluded.last_failure_class,
              last_error_summary = excluded.last_error_summary,
              updated_at_ms = excluded.updated_at_ms`,
        )
      }),
      deleteHealth: (targetKey) =>
        run(
          db,
          targetKey === undefined
            ? sql`DELETE FROM ${sql.identifier(TABLE_HEALTH)}`
            : sql`DELETE FROM ${sql.identifier(TABLE_HEALTH)} WHERE target_key = ${targetKey}`,
        ),
      toolCompleted: Effect.fn("RecoveryStore.toolCompleted")(function* (input) {
        const rows = yield* all(db, sql`SELECT tool_call_id FROM ${sql.identifier(TABLE_TOOL)}
            WHERE session_id = ${input.sessionID} AND step_id = ${input.stepID} AND tool_call_id = ${input.toolCallID}`,
        )
        return rows.length > 0
      }),
      recordTool: Effect.fn("RecoveryStore.recordTool")(function* (input) {
        const now = yield* Clock.currentTimeMillis
        yield* run(db, sql`INSERT INTO ${sql.identifier(TABLE_TOOL)} (session_id, step_id, tool_call_id, completed_at_ms)
            VALUES (${input.sessionID}, ${input.stepID}, ${input.toolCallID}, ${now})
            ON CONFLICT(session_id, step_id, tool_call_id) DO NOTHING`,
        )
      }),
      discardAttempt: Effect.fn("RecoveryStore.discardAttempt")(function* (input) {
        const now = yield* Clock.currentTimeMillis
        yield* run(db, sql`INSERT INTO ${sql.identifier(TABLE_DISCARDED)} (attempt_id, session_id, step_id, discarded_at_ms)
            VALUES (${input.attemptID}, ${input.sessionID}, ${input.stepID}, ${now})
            ON CONFLICT(attempt_id) DO NOTHING`,
        )
      }),
      discardedAttempts: Effect.fn("RecoveryStore.discardedAttempts")(function* (input) {
        const rows = yield* all(db, sql`SELECT attempt_id FROM ${sql.identifier(TABLE_DISCARDED)}
            WHERE session_id = ${input.sessionID} AND step_id = ${input.stepID} ORDER BY discarded_at_ms ASC`,
        )
        return rows.map((row) => String(row.attempt_id))
      }),
    })
  }),
)

export const node = makeGlobalNode({ service: Service, layer, deps: [Database.node] })

/** In-memory store used by unit tests and by the recovery engine's own concurrency tests. */
export const memory = () =>
  Layer.sync(Service, () => {
    const sessions = new Map<string, Recovery.SessionState>()
    const health = new Map<string, Recovery.ProviderHealthSnapshot>()
    const tools = new Set<string>()
    const discarded = new Map<string, Array<string>>()
    const toolKey = (input: { sessionID: string; stepID: string; toolCallID: string }) =>
      `${input.sessionID}\u0000${input.stepID}\u0000${input.toolCallID}`
    return Service.of({
      migrations: Effect.void,
      getSession: (sessionID) => Effect.sync(() => sessions.get(sessionID)),
      putSession: (state) => Effect.sync(() => void sessions.set(state.sessionID, state)),
      deleteSession: (sessionID) => Effect.sync(() => void sessions.delete(sessionID)),
      unfinishedSessions: Effect.sync(() =>
        [...sessions.values()].filter((state) => state.phase !== "RESOLVED" && state.phase !== "EXHAUSTED"),
      ),
      getHealth: (targetKey) => Effect.sync(() => health.get(targetKey)),
      allHealth: Effect.sync(() => [...health.values()]),
      putHealth: (snapshot) => Effect.sync(() => void health.set(snapshot.targetKey, snapshot)),
      deleteHealth: (targetKey) =>
        Effect.sync(() => {
          if (targetKey === undefined) health.clear()
          else health.delete(targetKey)
        }),
      toolCompleted: (input) => Effect.sync(() => tools.has(toolKey(input))),
      recordTool: (input) => Effect.sync(() => void tools.add(toolKey(input))),
      discardAttempt: (input) =>
        Effect.sync(() => {
          const key = `${input.sessionID}\u0000${input.stepID}`
          const list = discarded.get(key) ?? []
          if (!list.includes(input.attemptID)) list.push(input.attemptID)
          discarded.set(key, list)
        }),
      discardedAttempts: (input) =>
        Effect.sync(() => Option.getOrElse(Option.fromNullishOr(discarded.get(`${input.sessionID}\u0000${input.stepID}`)), () => [])),
    })
  })
