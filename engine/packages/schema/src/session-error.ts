export * as SessionError from "./session-error.js"

import { Schema } from "effect"
import { NonNegativeInt, optional } from "./schema.js"
import { Recovery } from "./recovery.js"

export interface Error extends Schema.Schema.Type<typeof Error> {}
export const Error = Schema.Struct({
  type: Schema.String,
  message: Schema.String,
  status: Schema.Int.check(Schema.isBetween({ minimum: 100, maximum: 599 })).pipe(optional),
  response: Schema.Struct({ body: Schema.String }).pipe(optional),
  /** How long the provider asked to wait before trying again, counted from when the failure was recorded. */
  retryAfterMs: NonNegativeInt.pipe(optional),
  /** WideCode: the recovery taxonomy classification of this failure, when the recovery engine classified it. */
  failureClass: Recovery.FailureClass.pipe(optional),
  /** WideCode: what the recovery engine did or is waiting on, so the app can render it without re-deriving anything. */
  recovery: Recovery.ClassifiedFailure.pipe(optional),
}).annotate({ identifier: "Session.StructuredError" })
