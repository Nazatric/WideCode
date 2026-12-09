export * as ExtensionPreview from "./preview.js"

import { Effect } from "effect"
import { isFailure, parse, type Source } from "./source.js"

/**
 * Reading a skill before installing it.
 *
 * A skill is instructions the agent will follow, so "install" without "read" asks a person to trust a repository they
 * have not seen. This fetches the `SKILL.md` itself from the raw GitHub host and hands back the text: the app shows it,
 * the person decides, and nothing has run.
 *
 * Everything is capped and time-limited: a skill is a document, not a download.
 */
export const MAX_BYTES = 200_000
export const TIMEOUT_MS = 8_000

export interface Preview {
  readonly markdown: string
  /** The URL the text came from, so the app can open it too. */
  readonly url: string
  /** True when the file was longer than the cap and the tail was dropped. */
  readonly truncated: boolean
}

export interface Failure {
  readonly _tag: "Preview.Failed"
  readonly reason: string
}

export type Result = Preview | Failure

const failed = (reason: string): Failure => ({ _tag: "Preview.Failed", reason })

/**
 * The raw URL of a skill's SKILL.md.
 *
 * `owner/repo@skill` and `https://github.com/owner/repo/tree/main/dir` both mean "a folder inside the repository", and
 * `SKILL.md` sits in it; a bare repository keeps it at the root.
 */
export function urlFor(source: Source): Failure | string {
  if (source.kind !== "github") return failed("only a skill from GitHub can be previewed before it is installed")
  const ref = source.ref ?? "HEAD"
  const directory = (source.path ?? source.skill ?? "").replace(/^\/+|\/+$/g, "")
  const base = [source.owner, source.repo, ref, ...(directory ? [directory] : [])].join("/")
  return `https://raw.githubusercontent.com/${base}/SKILL.md`
}

/** Text for the sheet, with the header fields a person reads first. */
export function summarize(markdown: string) {
  const lines = markdown.split("\n")
  const header: Array<string> = []
  if (lines[0]?.trim() === "---") {
    const end = lines.findIndex((line, index) => index > 0 && line.trim() === "---")
    if (end > 0) header.push(...lines.slice(1, end))
  }
  const field = (key: string) => header.find((line) => line.startsWith(`${key}:`))?.slice(key.length + 1).trim().replace(/^["']|["']$/g, "")
  return {
    name: field("name"),
    description: field("description"),
    body: markdown,
  }
}

export interface Options {
  readonly fetch?: (url: string) => Promise<{ readonly ok: boolean; readonly status: number; readonly text: string }>
  readonly timeoutMs?: number
}

/**
 * Fetches one skill's SKILL.md.
 *
 * A failure here is ordinary, not exceptional: a typo in a repository name, a private repository, a phone without a
 * network. Each returns a sentence the sheet can show instead of an exception the app has to guess at.
 */
export function read(source: string, options: Options = {}): Effect.Effect<Result> {
  const parsed = parse(source)
  if (isFailure(parsed)) return Effect.succeed(failed(parsed.reason))
  const url = urlFor(parsed)
  if (typeof url !== "string") return Effect.succeed(url)
  const timeoutMs = options.timeoutMs ?? TIMEOUT_MS
  const request = options.fetch ?? defaultFetch(timeoutMs)
  return Effect.promise(async () => {
    try {
      const response = await request(url)
      if (!response.ok) {
        if (response.status === 404) return failed("that repository has no SKILL.md where the link says it is")
        return failed(`GitHub answered ${response.status}`)
      }
      const text = response.text
      const truncated = text.length > MAX_BYTES
      return { markdown: truncated ? text.slice(0, MAX_BYTES) : text, url, truncated }
    } catch (error) {
      return failed(error instanceof Error ? error.message : String(error))
    }
  })
}

function defaultFetch(timeoutMs: number) {
  return async (url: string) => {
    const controller = new AbortController()
    const timer = setTimeout(() => controller.abort(), timeoutMs)
    try {
      const response = await fetch(url, { signal: controller.signal, redirect: "follow" })
      return { ok: response.ok, status: response.status, text: await response.text() }
    } finally {
      clearTimeout(timer)
    }
  }
}
