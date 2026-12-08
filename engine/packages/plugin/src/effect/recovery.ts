import type { Recovery } from "@opencode/schema/recovery"

/**
 * WideCode's typing extension hooks. They let a plugin influence recovery without reimplementing it:
 *
 * - `classify` sees a failure after the built-in classifier ran and may replace its verdict,
 * - `beforeFallback` sees the candidate list and may choose, or veto, the next target,
 * - `onEvent` observes every `recovery.*` event that is published to the SSE bus.
 *
 * All three are advisory: a hook that throws is logged and the built-in decision stands, so a broken plugin can never
 * strand a session.
 */
export interface RecoveryClassify {
  readonly sessionID?: string
  readonly stepID?: string
  readonly target: Recovery.Target
  /** The failure as the classifier resolved it; replace `classified` to override the decision. */
  classified: Recovery.ClassifiedFailure
  /** The raw provider message, for providers whose wording the plugin understands better. */
  readonly message: string
  readonly status?: number
}

export interface RecoveryFallbackCandidate {
  readonly target: Recovery.Target
  /** Why the resolver skipped this candidate, when it did. */
  readonly skipped?: string
}

export interface RecoveryBeforeFallback {
  readonly sessionID: string
  readonly stepID: string
  readonly from: Recovery.Target
  /** Candidates in the order the resolver would try them. */
  readonly candidates: ReadonlyArray<RecoveryFallbackCandidate>
  /** Set to force a target, including one the resolver skipped. */
  chosen?: Recovery.Target
  /** Set to `false` to stop the step instead of failing over. */
  allow?: boolean
}

export type RecoveryEventType =
  | "recovery.retry_scheduled"
  | "recovery.model_switched"
  | "recovery.auth_required"
  | "recovery.paused_offline"
  | "recovery.exhausted"
  | "recovery.resolved"

export interface RecoveryEvent {
  readonly type: RecoveryEventType
  readonly sessionID?: string
  readonly stepID?: string
  readonly target?: Recovery.Target
  readonly failureClass?: Recovery.FailureClass
  readonly message?: string
}

export interface RecoveryHooks {
  readonly classify: RecoveryClassify
  readonly beforeFallback: RecoveryBeforeFallback
  readonly onEvent: RecoveryEvent
}
