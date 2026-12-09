import { Schema } from "effect"
import { InvalidRequestError } from "../errors.js"
import { HttpApiEndpoint, HttpApiGroup, HttpApiSchema, OpenApi } from "effect/http-api"

/**
 * The extension surface: MCP servers, skills and plugins.
 *
 * These routes are global rather than per-Location: what is installed on this phone, and what is waiting for a tap, is
 * a property of the device, not of a project directory. `request` never installs anything — an approval does, and the
 * approval can only come from the app's Allow/Deny card.
 */
export const Kind = Schema.Literals(["mcp", "skill", "plugin"]).annotate({ identifier: "Extension.Kind" })

export const State = Schema.Literals(["pending", "installing", "installed", "failed", "denied"]).annotate({
  identifier: "Extension.State",
})

export const Record = Schema.Struct({
  id: Schema.String,
  kind: Kind,
  name: Schema.String,
  source: Schema.String,
  catalog: Schema.String,
  state: State,
  permissions: Schema.Array(Schema.String),
  downloadMb: Schema.Number,
  heavy: Schema.Boolean,
  message: Schema.String,
  /** The provisioning steps the install will run, and which one is running (1-based; 0 before it starts). */
  steps: Schema.optional(Schema.Array(Schema.String)),
  step: Schema.optional(Schema.Number),
  updatedAt: Schema.Number,
  /** The project an MCP entry belongs to; empty for skills and plugins. */
  directory: Schema.optional(Schema.String),
  /**
   * The live state of an MCP connection — `connected`, `pending`, `disabled`, `failed`, `needs_auth` — read from the
   * engine at the moment the list is served. Absent for skills and plugins, which have no connection to report.
   */
  status: Schema.optional(Schema.String),
  /** Why a connection failed or wants a sign-in, when the engine says. */
  error: Schema.optional(Schema.String),
}).annotate({ identifier: "Extension.Record" })

export const TogglePayload = Schema.Struct({
  enabled: Schema.Boolean,
}).annotate({ identifier: "Extension.Toggle" })

export const Entry = Schema.Struct({
  id: Schema.String,
  kind: Kind,
  name: Schema.String,
  description: Schema.String,
  category: Schema.String,
  source: Schema.String,
  badges: Schema.Array(Schema.String),
  homepage: Schema.optional(Schema.String),
  requirements: Schema.optional(Schema.Array(Schema.String)),
  permissions: Schema.optional(Schema.Array(Schema.String)),
}).annotate({ identifier: "Extension.Entry" })

export const Server = Schema.Struct({
  name: Schema.String,
  title: Schema.optional(Schema.String),
  description: Schema.String,
  version: Schema.String,
  repository: Schema.optional(Schema.String),
  /** The source WideCode would install, when the registry entry can run on a phone. */
  source: Schema.optional(Schema.String),
  /** Why it cannot, when it cannot. */
  unsupported: Schema.optional(Schema.String),
  /** The same badges the shipped catalog uses, so the two lists read alike. */
  badges: Schema.Array(Schema.String),
}).annotate({ identifier: "Extension.RegistryServer" })

export const SkillPreview = Schema.Struct({
  /** The SKILL.md text, capped at 200 KB by the engine. */
  markdown: Schema.String,
  url: Schema.String,
  truncated: Schema.Boolean,
}).annotate({ identifier: "Extension.SkillPreview" })

export const RegistryPage = Schema.Struct({
  servers: Schema.Array(Server),
  next: Schema.optional(Schema.String),
}).annotate({ identifier: "Extension.RegistryPage" })

export const RequestPayload = Schema.Struct({
  source: Schema.String,
  /** The project an MCP server is installed into; ignored for skills and plugins. */
  directory: Schema.optional(Schema.String),
  kind: Schema.optional(Kind),
  name: Schema.optional(Schema.String),
  scope: Schema.optional(Schema.Literals(["global", "project"])),
  reason: Schema.optional(Schema.String),
}).annotate({ identifier: "Extension.Request" })

const CatalogQuery = Schema.Struct({
  q: Schema.optional(Schema.String),
  kind: Schema.optional(Kind),
  category: Schema.optional(Schema.String),
})

const RegistryQuery = Schema.Struct({
  q: Schema.optional(Schema.String),
  cursor: Schema.optional(Schema.String),
})

export const ExtensionsGroup = HttpApiGroup.make("server.extensions")
  .add(
    HttpApiEndpoint.get("extensions.list", "/api/extensions", {
      query: Schema.Struct({
        /** When given, MCP servers already configured in that project are adopted into the list. */
        directory: Schema.optional(Schema.String),
      }),
      success: Schema.Array(Record),
    }).annotateMerge(
      OpenApi.annotations({
        identifier: "extensions.list",
        summary: "List installed extensions",
        description: "Every MCP server, skill and plugin WideCode knows about, including the ones waiting for approval.",
      }),
    ),
  )
  .add(
    HttpApiEndpoint.get("extensions.catalog", "/api/extensions/catalog", {
      query: CatalogQuery,
      success: Schema.Array(Entry),
    }).annotateMerge(
      OpenApi.annotations({
        identifier: "extensions.catalog",
        summary: "Search the shipped catalog",
        description: "The offline starter catalog of MCP servers and skills known to run on an arm64 phone.",
      }),
    ),
  )
  .add(
    HttpApiEndpoint.get("extensions.registry", "/api/extensions/registry", {
      query: RegistryQuery,
      success: RegistryPage,
    }).annotateMerge(
      OpenApi.annotations({
        identifier: "extensions.registry",
        summary: "Search the Official MCP Registry",
        description:
          "Proxies the keyless registry so the phone never parses it: each server comes back with the source WideCode would install, or the reason it cannot run here.",
      }),
    ),
  )
  .add(
    HttpApiEndpoint.get("extensions.skill", "/api/extensions/skill", {
      query: Schema.Struct({ source: Schema.String }),
      success: SkillPreview,
      error: InvalidRequestError,
    }).annotateMerge(
      OpenApi.annotations({
        identifier: "extensions.skill",
        summary: "Read a skill before installing it",
        description:
          "Fetches the SKILL.md a GitHub link or owner/repo@skill points at, so the app can show the instructions a person is being asked to trust. Nothing is installed.",
      }),
    ),
  )
  .add(
    HttpApiEndpoint.post("extensions.request", "/api/extensions/request", {
      payload: RequestPayload,
      success: Record,
    }).annotateMerge(
      OpenApi.annotations({
        identifier: "extensions.request",
        summary: "Ask for an extension",
        description:
          "Plans an install and parks it as pending. Nothing runs until it is approved with a tap in the app; an agent that asks for this gets a card, not an install.",
      }),
    ),
  )
  .add(
    HttpApiEndpoint.post("extensions.approve", "/api/extensions/:id/approve", {
      params: { id: Schema.String },
      success: Record,
    }).annotateMerge(
      OpenApi.annotations({
        identifier: "extensions.approve",
        summary: "Approve an install",
        description: "Runs the plan: dependencies inside Ubuntu, then the entry. A new MCP is connected immediately.",
      }),
    ),
  )
  .add(
    HttpApiEndpoint.post("extensions.deny", "/api/extensions/:id/deny", {
      params: { id: Schema.String },
      success: Record,
    }).annotateMerge(
      OpenApi.annotations({
        identifier: "extensions.deny",
        summary: "Refuse an install",
        description: "Keeps the record so the card stops asking, and runs nothing.",
      }),
    ),
  )
  .add(
    HttpApiEndpoint.post("extensions.toggle", "/api/extensions/:id/toggle", {
      params: { id: Schema.String },
      payload: TogglePayload,
      success: Record,
    }).annotateMerge(
      OpenApi.annotations({
        identifier: "extensions.toggle",
        summary: "Enable or disable an installed extension",
        description:
          "Connects or disconnects an MCP server without uninstalling it: its entry and its files stay, and only its tools come and go.",
      }),
    ),
  )
  .add(
    HttpApiEndpoint.delete("extensions.remove", "/api/extensions/:id", {
      params: { id: Schema.String },
      success: HttpApiSchema.NoContent,
    }).annotateMerge(
      OpenApi.annotations({
        identifier: "extensions.remove",
        summary: "Uninstall an extension",
        description: "Disconnects and removes the MCP entry, or deletes the skill's directory.",
      }),
    ),
  )
