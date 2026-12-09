export * as ExternalAccess from "./external-access.js"

import { Schema } from "effect"

/**
 * How much of the phone the agent may touch — the engine's half of Settings → Phone files.
 *
 * The phone decides the mode and tells the engine at start (`WIDECODE_EXTERNAL_ACCESS`); the engine is what enforces it,
 * because the enforcement belongs next to the file tools rather than in a screen. An unreadable or unknown value is the
 * narrow mode, never the wide one.
 *
 *  - `workspace`: every external path is refused, with a message that says where the switch is. PRoot does not even
 *    mount the phone's storage in this mode.
 *  - `read`: reading and copying external files is allowed without a card (the mode was chosen for exactly that);
 *    writes and deletes still ask, and in this mode they are never remembered, so "always allow" cannot quietly turn
 *    into full access.
 *  - `full`: reads and writes are allowed; a policy that denies the path still wins.
 */
export const Mode = Schema.Literals(["workspace", "read", "full"])
export type Mode = typeof Mode.Type

export const ENV = "WIDECODE_EXTERNAL_ACCESS"
export const ROOT_ENV = "WIDECODE_EXTERNAL_ROOT"

/** What a request becomes under a mode. `legacy` means the mode was never set: keep the pre-mode prompts. */
export type Decision = "legacy" | "allow" | "ask" | "ask-every-time" | "deny"

export const BLOCKED =
  "External files are off on this phone. To let the agent read files outside the workspace, turn on Read & copy in Settings → Phone files."

/**
 * The mode the phone set, or undefined on a desktop where nothing set one.
 *
 * `process` is not guaranteed to exist (the workerd profile has no env), so the read is guarded rather than assumed.
 */
export function current(): Mode | undefined {
  const raw = (() => {
    try {
      return typeof process === "undefined" ? undefined : process.env[ENV]
    } catch {
      return undefined
    }
  })()
  if (raw === undefined || raw === "") return undefined
  return raw === "read" || raw === "full" || raw === "workspace" ? raw : "workspace"
}

/** Where the phone's storage is mounted inside the rootfs, when it is mounted at all. */
export function root(): string | undefined {
  const raw = (() => {
    try {
      return typeof process === "undefined" ? undefined : process.env[ROOT_ENV]
    } catch {
      return undefined
    }
  })()
  return raw === undefined || raw === "" ? undefined : raw
}

/**
 * The decision for one external operation.
 *
 * A write under `read` is `ask-every-time` rather than `ask`: the difference is whether the approval may be saved, and
 * a saved approval in that mode is full access granted by a tap that did not say so.
 */
export function decide(mode: Mode | undefined, operation: "read" | "write"): Decision {
  switch (mode) {
    case undefined:
      return "legacy"
    case "workspace":
      return "deny"
    case "read":
      return operation === "read" ? "allow" : "ask-every-time"
    case "full":
      return "allow"
  }
}

/** One line for a tool's error, when a path was refused. */
export function refusal(mode: Mode | undefined): string {
  if (mode === "read") return "This phone is in Read & copy mode: files outside the workspace can be read and copied, but not changed."
  return BLOCKED
}
