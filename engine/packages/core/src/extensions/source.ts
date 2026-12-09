export * as ExtensionSource from "./source.js"

/**
 * Where an extension comes from.
 *
 * Every install in WideCode starts from a string a person typed or an agent proposed: a GitHub repository, an npm
 * package, a `uvx` package, a remote MCP URL, or one of the servers bundled with the app. This module is the one place
 * that decides what a string means, so the Android form, the registry client, the install planner and the agent tools
 * all agree about it.
 */
export type Source =
  | { readonly kind: "github"; readonly owner: string; readonly repo: string; readonly ref?: string; readonly path?: string; readonly skill?: string }
  | { readonly kind: "npm"; readonly name: string; readonly version?: string }
  | { readonly kind: "pypi"; readonly name: string; readonly version?: string }
  | { readonly kind: "remote"; readonly url: string; readonly transport: "http" | "sse" }
  | { readonly kind: "builtin"; readonly id: string }

export type Failure = { readonly kind: "invalid"; readonly reason: string }
export type Result = Source | Failure

export const isFailure = (result: Result): result is Failure => result.kind === "invalid"

const OWNER = /^[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?$/
const REPO = /^[A-Za-z0-9._-]+$/
const NPM = /^(?:@[a-z0-9][a-z0-9._-]*\/)?[a-z0-9][a-z0-9._-]*$/
const PYPI = /^[A-Za-z0-9][A-Za-z0-9._-]*$/
const SKILL = /^[A-Za-z0-9][A-Za-z0-9._-]*$/

const invalid = (reason: string): Failure => ({ kind: "invalid", reason })

/** `name@version`, splitting on the last `@` so a scoped npm name keeps its own. */
function splitVersion(value: string) {
  const at = value.lastIndexOf("@")
  if (at <= 0) return { name: value, version: undefined }
  return { name: value.slice(0, at), version: value.slice(at + 1) }
}

function github(owner: string, repo: string, rest?: { ref?: string; path?: string; skill?: string }): Result {
  if (!OWNER.test(owner)) return invalid(`"${owner}" is not a GitHub owner`)
  if (!REPO.test(repo) || repo === "." || repo === "..") return invalid(`"${repo}" is not a GitHub repository`)
  return {
    kind: "github",
    owner,
    repo: repo.replace(/\.git$/, ""),
    ...(rest?.ref ? { ref: rest.ref } : {}),
    ...(rest?.path ? { path: rest.path } : {}),
    ...(rest?.skill ? { skill: rest.skill } : {}),
  }
}

/** `https://github.com/owner/repo`, with an optional `/tree/<ref>/<path>` tail. */
function fromGithubURL(url: URL): Result {
  const segments = url.pathname.split("/").filter((part) => part.length > 0)
  if (segments.length < 2) return invalid("a GitHub link needs an owner and a repository")
  const [owner, rawRepo, marker, ref, ...rest] = segments
  const repo = rawRepo.replace(/\.git$/, "")
  if (marker === undefined) return github(owner, repo)
  if (marker !== "tree" && marker !== "blob") return github(owner, repo)
  if (ref === undefined) return invalid("a GitHub tree link needs a branch, tag or commit")
  const target = rest.join("/")
  // `blob` points at one file; a SKILL.md link installs the directory that holds it
  const path = marker === "blob" ? target.replace(/\/?SKILL\.md$/i, "") : target
  return github(owner, repo, { ref, ...(path ? { path } : {}) })
}

/** Reads the string a person pasted. Never throws: a bad string comes back as a reason to show. */
export function parse(input: string): Result {
  const text = input.trim()
  if (text.length === 0) return invalid("paste a GitHub repository, an npm or PyPI package, or an MCP URL")

  if (text.startsWith("@")) {
    const { name, version } = splitVersion(text)
    if (!NPM.test(name)) return invalid(`"${name}" is not an npm package`)
    return { kind: "npm", name, ...(version ? { version } : {}) }
  }

  const scheme = /^([a-z][a-z0-9+.-]*):\/\//i.exec(text)
  if (scheme) {
    let url: URL
    try {
      url = new URL(text)
    } catch {
      return invalid(`"${text}" is not a valid URL`)
    }
    if (url.protocol !== "http:" && url.protocol !== "https:") return invalid("only http and https sources are supported")
    const host = url.hostname.toLowerCase().replace(/^www\./, "")
    if (host === "github.com") return fromGithubURL(url)
    if (url.pathname.endsWith(".git")) return invalid("only GitHub repositories can be installed from a git URL")
    const transport = /sse$/i.test(url.pathname) || url.searchParams.get("transport") === "sse" ? "sse" : "http"
    return { kind: "remote", url: url.toString(), transport }
  }

  const prefixed = /^([a-z]+):(.+)$/i.exec(text)
  if (prefixed && !text.startsWith("//")) {
    const [, rawPrefix, rest] = prefixed
    const prefix = rawPrefix.toLowerCase()
    if (prefix === "github") {
      const [owner, repo, ...tail] = rest.split("/")
      if (!owner || !repo) return invalid("use github:owner/repo")
      return github(owner, repo, tail.length > 0 ? { path: tail.join("/") } : undefined)
    }
    if (prefix === "npm" || prefix === "node") {
      const { name, version } = splitVersion(rest)
      if (!NPM.test(name)) return invalid(`"${name}" is not an npm package`)
      return { kind: "npm", name, ...(version ? { version } : {}) }
    }
    if (prefix === "pypi" || prefix === "pip" || prefix === "uvx" || prefix === "uv") {
      const { name, version } = splitVersion(rest)
      if (!PYPI.test(name)) return invalid(`"${name}" is not a Python package`)
      return { kind: "pypi", name, ...(version ? { version } : {}) }
    }
    if (prefix === "builtin") return { kind: "builtin", id: rest }
    if (prefix === "http" || prefix === "https") return invalid("write the full URL instead")
  }

  // `owner/repo` or `owner/repo@skill`
  const at = text.lastIndexOf("@")
  const head = at > 0 ? text.slice(0, at) : text
  const skill = at > 0 ? text.slice(at + 1) : undefined
  if (head.includes("/")) {
    const parts = head.split("/")
    if (parts.length !== 2) return invalid("use owner/repo, or paste the full GitHub link")
    if (skill !== undefined && !SKILL.test(skill)) return invalid(`"${skill}" is not a skill name`)
    return github(parts[0], parts[1], skill ? { skill } : undefined)
  }

  // a bare name is an npm package: the shortest thing a person types
  if (NPM.test(text)) return { kind: "npm", name: text }
  return invalid(`"${text}" is not something WideCode can install`)
}

/** A stable key for the same source, so an install can be recognised as an update. */
export function key(source: Source): string {
  switch (source.kind) {
    case "github":
      return `github:${source.owner}/${source.repo}${source.skill ? `#${source.skill}` : ""}`
    case "npm":
      return `npm:${source.name}`
    case "pypi":
      return `pypi:${source.name}`
    case "remote":
      return `remote:${source.url}`
    case "builtin":
      return `builtin:${source.id}`
  }
}

/** The name an install gets when the caller did not choose one. */
export function suggestedName(source: Source): string {
  const slug = (value: string) =>
    value
      // GhidraMCP and REATool read as ghidra-mcp and rea-tool, not as one long word
      .replace(/([a-z0-9])([A-Z])/g, "$1-$2")
      .replace(/([A-Z]+)([A-Z][a-z])/g, "$1-$2")
      .toLowerCase()
      .replace(/[^a-z0-9]+/g, "-")
      .replace(/^-+|-+$/g, "")
      .slice(0, 40)
  switch (source.kind) {
    case "github":
      return slug(source.skill ?? source.repo) || "extension"
    case "npm":
      return slug(source.name.replace(/^@[^/]+\//, "")) || "extension"
    case "pypi":
      return slug(source.name) || "extension"
    case "remote": {
      try {
        const host = new URL(source.url).hostname.replace(/^www\./, "")
        const leaf = new URL(source.url).pathname.split("/").filter(Boolean).pop()
        return slug(leaf ? `${host}-${leaf}` : host) || "remote"
      } catch {
        return "remote"
      }
    }
    case "builtin":
      return slug(source.id) || "extension"
  }
}

/** How the source reads in a list: what to call it and where it came from. */
export function describe(source: Source): { readonly name: string; readonly origin: string } {
  switch (source.kind) {
    case "github":
      return {
        name: source.skill ?? source.repo,
        origin: `github.com/${source.owner}/${source.repo}${source.path ? `/${source.path}` : ""}${source.ref ? `@${source.ref}` : ""}`,
      }
    case "npm":
      return { name: source.name, origin: `npm:${source.name}${source.version ? `@${source.version}` : ""}` }
    case "pypi":
      return { name: source.name, origin: `pypi:${source.name}${source.version ? `==${source.version}` : ""}` }
    case "remote":
      return { name: suggestedName(source), origin: source.url }
    case "builtin":
      return { name: source.id, origin: "built in" }
  }
}
