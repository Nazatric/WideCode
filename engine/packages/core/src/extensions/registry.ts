export * as ExtensionRegistry from "./registry.js"

import { parse, type Source } from "./source.js"
import type { Requirement } from "./runtime.js"

/**
 * The Official MCP Registry, read directly from the phone.
 *
 * `https://registry.modelcontextprotocol.io/v0.1/servers` is free and keyless, which is why WideCode can show a live
 * marketplace with no account. The wire format is parsed defensively — the registry is young and has shipped both a
 * flat server object and one nested under `server` — so a shape change shows fewer fields rather than an empty screen.
 */
export const BASE = "https://registry.modelcontextprotocol.io/v0.1/servers"

export interface WireResponse {
  readonly ok: boolean
  readonly status: number
  json(): Promise<unknown>
}

export type WireFetch = (url: string, init?: { readonly headers?: Readonly<Record<string, string>>; readonly signal?: AbortSignal }) => Promise<WireResponse>

export interface Package {
  readonly registryType: string
  readonly identifier: string
  readonly version?: string
  readonly runtimeHint?: string
}

export interface Remote {
  readonly type: string
  readonly url: string
}

export interface Server {
  /** Reverse-DNS name, e.g. `io.github.morluto/rea`. */
  readonly name: string
  readonly title?: string
  readonly description: string
  readonly version: string
  readonly repository?: string
  readonly packages: ReadonlyArray<Package>
  readonly remotes: ReadonlyArray<Remote>
  readonly updated?: string
}

export interface Page {
  readonly servers: ReadonlyArray<Server>
  readonly next?: string
  readonly count: number
}

export class RegistryError extends Error {
  readonly status: number
  constructor(message: string, status: number) {
    super(message)
    this.name = "ExtensionRegistry.RegistryError"
    this.status = status
  }
}

const record = (value: unknown): Record<string, unknown> | undefined =>
  typeof value === "object" && value !== null && !Array.isArray(value) ? (value as Record<string, unknown>) : undefined

const text = (value: unknown): string | undefined => (typeof value === "string" && value.length > 0 ? value : undefined)

const list = (value: unknown): ReadonlyArray<unknown> => (Array.isArray(value) ? value : [])

function parsePackage(value: unknown): Package | undefined {
  const raw = record(value)
  if (!raw) return undefined
  const registryType = text(raw.registryType) ?? text(raw.registry_type) ?? text(raw.registryName)
  const identifier = text(raw.identifier) ?? text(raw.name)
  if (!registryType || !identifier) return undefined
  return {
    registryType: registryType.toLowerCase(),
    identifier,
    ...(text(raw.version) ? { version: text(raw.version)! } : {}),
    ...(text(raw.runtimeHint) ?? text(raw.runtime_hint) ? { runtimeHint: text(raw.runtimeHint) ?? text(raw.runtime_hint)! } : {}),
  }
}

function parseRemote(value: unknown): Remote | undefined {
  const raw = record(value)
  if (!raw) return undefined
  const url = text(raw.url)
  if (!url) return undefined
  return { type: (text(raw.type) ?? "streamable-http").toLowerCase(), url }
}

/** One registry record: `{ server: {...}, _meta }` today, a flat object in older responses. */
export function parseServer(value: unknown): Server | undefined {
  const outer = record(value)
  if (!outer) return undefined
  const raw = record(outer.server) ?? outer
  const name = text(raw.name) ?? text(raw.id)
  if (!name) return undefined
  const repository = record(raw.repository)
  return {
    name,
    ...(text(raw.title) ? { title: text(raw.title)! } : {}),
    description: text(raw.description) ?? "",
    version: text(raw.version) ?? "latest",
    ...(text(repository?.url) ?? text(raw.repository) ? { repository: text(repository?.url) ?? text(raw.repository)! } : {}),
    packages: list(raw.packages).map(parsePackage).filter((entry): entry is Package => entry !== undefined),
    remotes: list(raw.remotes).map(parseRemote).filter((entry): entry is Remote => entry !== undefined),
    ...(text(raw.updatedAt) ?? text(raw.updated_at) ? { updated: text(raw.updatedAt) ?? text(raw.updated_at)! } : {}),
  }
}

export function parsePage(payload: unknown): Page {
  const raw = record(payload)
  // a bare array is what `?format=array` used to answer
  const entries = Array.isArray(payload) ? payload : list(raw?.servers)
  const servers = entries.map(parseServer).filter((entry): entry is Server => entry !== undefined)
  const metadata = record(raw?.metadata)
  const next = text(metadata?.nextCursor) ?? text(metadata?.next_cursor) ?? text(raw?.nextCursor)
  return { servers, ...(next ? { next } : {}), count: servers.length }
}

/** The best install source for a server: a remote endpoint first, then npm, then PyPI. */
export function sourceOf(server: Server): Source | undefined {
  const remote = server.remotes[0]
  if (remote) {
    const parsed = parse(remote.url)
    if (parsed.kind === "remote") return parsed
  }
  const npm = server.packages.find((entry) => entry.registryType === "npm")
  if (npm) {
    const parsed = parse(`npm:${npm.identifier}${npm.version ? `@${npm.version}` : ""}`)
    if (parsed.kind === "npm") return parsed
  }
  const pypi = server.packages.find((entry) => entry.registryType === "pypi" || entry.registryType === "python")
  if (pypi) {
    const parsed = parse(`pypi:${pypi.identifier}${pypi.version ? `@${pypi.version}` : ""}`)
    if (parsed.kind === "pypi") return parsed
  }
  return undefined
}

/** What an unknown server will need on the phone, from the shape of its packages. */
export function requirementsOf(server: Server): ReadonlyArray<Requirement> {
  const needs: Array<Requirement> = []
  if (server.packages.some((entry) => entry.registryType === "npm")) needs.push("node")
  if (server.packages.some((entry) => entry.registryType === "pypi" || entry.registryType === "python")) needs.push("python")
  return needs
}

/** Why a server cannot be installed: an OCI image needs docker, which PRoot does not give us. */
export function unsupported(server: Server): string | undefined {
  if (server.remotes.length > 0) return undefined
  if (server.packages.length === 0) return "the registry lists no package and no endpoint for it"
  if (!server.packages.some((entry) => ["npm", "pypi", "python"].includes(entry.registryType)))
    return `only ${server.packages.map((entry) => entry.registryType).join(", ")} is published, and that needs an x86 container`
  return undefined
}

export interface SearchOptions {
  readonly query?: string
  readonly cursor?: string
  readonly limit?: number
  readonly signal?: AbortSignal
}

export class Client {
  private readonly fetch: WireFetch
  private readonly base: string

  constructor(fetch: WireFetch, base: string = BASE) {
    this.fetch = fetch
    this.base = base
  }

  /** One page of results. `next` is the cursor for the page after it. */
  async search(options: SearchOptions = {}): Promise<Page> {
    const url = new URL(this.base)
    if (options.query && options.query.trim().length > 0) url.searchParams.set("search", options.query.trim())
    if (options.cursor) url.searchParams.set("cursor", options.cursor)
    url.searchParams.set("limit", String(Math.min(Math.max(options.limit ?? 30, 1), 100)))
    const response = await this.fetch(url.toString(), {
      headers: { accept: "application/json" },
      ...(options.signal ? { signal: options.signal } : {}),
    })
    if (!response.ok) throw new RegistryError(`the MCP registry answered ${response.status}`, response.status)
    const payload = await response.json().catch(() => undefined)
    return parsePage(payload)
  }

  /** One server by its reverse-DNS name, for the preview screen. */
  async get(name: string, options: { readonly signal?: AbortSignal } = {}): Promise<Server> {
    const url = new URL(`${this.base}/${encodeURIComponent(name)}`)
    const response = await this.fetch(url.toString(), {
      headers: { accept: "application/json" },
      ...(options.signal ? { signal: options.signal } : {}),
    })
    if (!response.ok) throw new RegistryError(`the MCP registry answered ${response.status}`, response.status)
    const payload = await response.json().catch(() => undefined)
    const direct = parseServer(payload)
    if (direct) return direct
    const page = parsePage(payload)
    const first = page.servers[0]
    if (!first) throw new RegistryError(`${name} is not in the MCP registry`, 404)
    return first
  }
}
