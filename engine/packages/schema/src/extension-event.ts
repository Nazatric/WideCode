export * as ExtensionEvent from "./extension-event.js"

import { Schema } from "effect"
import { Event } from "./event.js"

/**
 * Extensions: MCP servers, skills and plugins that WideCode installs on the phone.
 *
 * The browser, the chat and the agent all change the same three lists, and all three can be changed while a chat is
 * open. These events are how every open screen learns that a list moved without polling, and how a phone that is
 * asleep learns that an agent is waiting for a tap.
 */
const kind = Schema.Literals(["mcp", "skill", "plugin"])

/** One of the three lists changed: the item is installed, updated or gone. */
export const Updated = Event.ephemeral({
  type: "extension.updated",
  schema: {
    kind,
    name: Schema.String,
    /** `installed`, `updated`, `removed` or `failed`. */
    change: Schema.String,
    message: Schema.optional(Schema.String),
  },
})

/**
 * Something is waiting for a person: an agent asked to install an extension, an install needs an Android permission,
 * or one needs a credential. The phone shows an Allow/Deny card and a high-priority notification from this.
 */
export const ApprovalRequested = Event.ephemeral({
  type: "extension.approval.requested",
  schema: {
    id: Schema.String,
    kind,
    name: Schema.String,
    source: Schema.String,
    reason: Schema.String,
    /** Android permissions the install will ask for, if it is approved. */
    permissions: Schema.Array(Schema.String),
    /** Download size of the dependency install, in megabytes, so the card can say what it costs. */
    downloadMb: Schema.optional(Schema.Number),
    heavy: Schema.optional(Schema.Boolean),
  },
})

/** The person answered an approval request. */
export const ApprovalDecided = Event.ephemeral({
  type: "extension.approval.decided",
  schema: {
    id: Schema.String,
    approved: Schema.Boolean,
  },
})

/** Progress of a dependency install inside PRoot Ubuntu, so the screen can show a terminal, not a spinner. */
export const InstallProgress = Event.ephemeral({
  type: "extension.install.progress",
  schema: {
    id: Schema.String,
    name: Schema.String,
    /** `step`, `done` or `error`. */
    phase: Schema.String,
    label: Schema.String,
    /** The tail of the command's output, bounded by the emitter. */
    output: Schema.optional(Schema.String),
  },
})

export const Definitions = Event.inventory(Updated, ApprovalRequested, ApprovalDecided, InstallProgress)
