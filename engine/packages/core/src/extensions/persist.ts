export * as ExtensionPersist from "./persist.js"

import { Mcp } from "@opencode/schema/mcp"

/**
 * Making an install survive a restart.
 *
 * `Mcp.Service.add` is runtime state: it seeds the connection layer for this process and nothing else. An install that
 * only did that would look finished, work until the phone rebooted, and then vanish — the worst kind of bug, because it
 * reports success. These are the pure pieces of the fix: strip the comments a `.jsonc` may carry, and merge one entry
 * into a config document without touching anything else in it. The reading and writing is in `host.ts`.
 *
 * Everything here is total: a document this cannot understand is reported as unreadable rather than guessed at, and the
 * caller then keeps the install live for the session and says so.
 */

/** The config files the phone's engine reads, most specific first. `PhoneBridge` writes the same `.jsonc`. */
export const CONFIG_FILES = ["/root/.config/opencode/opencode.jsonc", "/root/.config/opencode/opencode.json"] as const

/**
 * Where the extension list itself is kept.
 *
 * An MCP entry survives a restart because it is a line in `opencode.jsonc`. A skill survives because its files are on
 * disk — but the *record* of it did not, so after the engine restarted the phone showed nothing installed while the
 * skill's folder was still there, which reads as "it was never installed" rather than "the list forgot". This file is
 * that list: small, ours, and rewritten on every change.
 */
export const RECORDS_FILE = "/root/.config/opencode/widecode-extensions.json"

/**
 * The records a previous run wrote, or null when the file is missing or is not the array this expects.
 *
 * Total on purpose: a corrupt list must mean "start empty", never a failed start. Records are advisory — the files an
 * install wrote are the truth — so throwing them away costs a refresh, not the app.
 */
export function parseRecords(text: string): ReadonlyArray<Record<string, unknown>> | null {
  let parsed: unknown
  try {
    parsed = JSON.parse(text)
  } catch {
    return null
  }
  if (!Array.isArray(parsed)) return null
  return parsed.filter(
    (item): item is Record<string, unknown> =>
      typeof item === "object" && item !== null && typeof (item as Record<string, unknown>).id === "string",
  )
}

/**
 * Removes `//` and `/* *\/` comments without touching the inside of a string.
 *
 * A regex cannot do this: `"http://127.0.0.1:41337/mcp"` is a URL, not a comment. The scan tracks strings and escapes,
 * which is the whole difference between a working merge and a config file that no longer parses.
 */
export function stripComments(text: string): string {
  let out = ""
  let inString = false
  let escaped = false
  for (let index = 0; index < text.length; index++) {
    const char = text[index]
    const next = text[index + 1]
    if (inString) {
      out += char
      if (escaped) escaped = false
      else if (char === "\\") escaped = true
      else if (char === '"') inString = false
      continue
    }
    if (char === '"') {
      inString = true
      out += char
      continue
    }
    if (char === "/" && next === "/") {
      while (index < text.length && text[index] !== "\n") index++
      out += "\n"
      continue
    }
    if (char === "/" && next === "*") {
      index += 2
      while (index < text.length && !(text[index] === "*" && text[index + 1] === "/")) index++
      index++
      continue
    }
    out += char
  }
  return out
}

/** A config document, or the reason it could not be read. */
export type Document = { readonly type: "document"; readonly info: Record<string, unknown> } | { readonly type: "unreadable"; readonly reason: string }

/**
 * Parses a config file. JSON trailing commas are tolerated — they are the one thing `.jsonc` files in the wild carry
 * that a strict parser rejects and a person would never think of as a syntax error.
 */
export function parseDocument(text: string | undefined): Document {
  if (text === undefined) return { type: "document", info: {} }
  if (text.trim() === "") return { type: "document", info: {} }
  const cleaned = stripComments(text).replace(/,(\s*[}\]])/g, "$1")
  try {
    const parsed: unknown = JSON.parse(cleaned)
    if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed))
      return { type: "unreadable", reason: "the file does not hold an object" }
    return { type: "document", info: parsed as Record<string, unknown> }
  } catch (error) {
    return { type: "unreadable", reason: error instanceof Error ? error.message : String(error) }
  }
}

/** The document an install leaves behind: the same object with one `mcp` entry added or replaced. */
export function withEntry(info: Record<string, unknown>, name: string, config: Mcp.ServerConfig): Record<string, unknown> {
  const existing = typeof info.mcp === "object" && info.mcp !== null && !Array.isArray(info.mcp) ? info.mcp : {}
  return { ...info, mcp: { ...(existing as Record<string, unknown>), [name]: config } }
}

/** The document an uninstall leaves behind: the entry gone, and every other key where it was. */
export function withoutEntry(info: Record<string, unknown>, name: string): Record<string, unknown> {
  if (typeof info.mcp !== "object" || info.mcp === null || Array.isArray(info.mcp)) return info
  const mcp = { ...(info.mcp as Record<string, unknown>) }
  delete mcp[name]
  // An empty `mcp` object is noise in a file a person may open and read.
  return Object.keys(mcp).length === 0 ? (({ mcp: _removed, ...rest }) => rest)(info) : { ...info, mcp }
}

/**
 * The document a "switched off" toggle leaves behind.
 *
 * The engine skips an MCP entry whose config says `disabled: true`. Writing that flag is what makes "off" mean off after
 * a restart: a toggle that only disconnected the live connection would come back on by itself the next time the phone
 * started, which is the same broken promise as an install that forgets.
 */
export function withEnabled(info: Record<string, unknown>, name: string, enabled: boolean): Record<string, unknown> {
  const mcp = info.mcp
  if (typeof mcp !== "object" || mcp === null || Array.isArray(mcp)) return info
  const entries = mcp as Record<string, unknown>
  const entry = entries[name]
  if (typeof entry !== "object" || entry === null || Array.isArray(entry)) return info
  const next = { ...(entry as Record<string, unknown>) }
  if (enabled) delete next.disabled
  else next.disabled = true
  return { ...info, mcp: { ...entries, [name]: next } }
}
