export * as ExtensionTool from "./tool.js"

import { ToolFailure } from "@opencode/ai/effect"
import { ExtensionEvent } from "@opencode/schema/extension-event"
import type { Context as PluginContext } from "@opencode/plugin/effect/plugin"
import { Effect, Schema } from "effect"
import { Bus } from "../bus.js"
import { Permission } from "../permission.js"
import { ExtensionService, approvalEvent } from "./service.js"

/**
 * The agent's own way to install.
 *
 * "Add this GitHub link MCP and configure it so you can use it here" is a reasonable thing to ask, and an agent that can
 * only answer "I cannot install things" is the wrong answer. These tools plan the install and park it — the person
 * still gets the Allow/Deny card, and the tool says so plainly, so a model never claims something is ready when it is
 * only waiting.
 */
export const installed = (record: ExtensionService.Extension) =>
  record.state === "pending"
    ? `Waiting for the user to approve ${record.name}. WideCode showed a card; nothing is installed until they tap Allow.`
    : `${record.name}: ${record.state}`

const install =
  (kind: "mcp" | "skill" | "plugin", extensions: ExtensionService.Interface, bus: Bus.Interface) =>
  (input: { source: string; name?: string; scope?: "global" | "project"; reason?: string }, context: unknown) =>
    Effect.gen(function* () {
      const record = yield* extensions
        .request({
          source: input.source,
          kind,
          ...(input.name ? { name: input.name } : {}),
          ...(input.scope ? { scope: input.scope } : {}),
          ...(input.reason ? { reason: input.reason } : {}),
        })
        .pipe(Effect.mapError((error) => new ToolFailure({ message: error.message, error })))
      // The phone shows the card from this event; the tool's answer is what the model sees.
      yield* bus
        .publish(
          ExtensionEvent.ApprovalRequested,
          approvalEvent(record.id, record, input.reason ?? `The agent asked to install ${record.name}`),
        )
        .pipe(Effect.catch(() => Effect.void))
      return {
        output: record,
        content: installed(record),
        metadata: { id: record.id, state: record.state, permissions: [...record.permissions], downloadMb: record.downloadMb },
      }
    })

const Source = Schema.String.annotate({
  description:
    "What to install: owner/repo, owner/repo@skill, a GitHub link, npm:package, pypi:package, uvx:package, or an MCP https URL.",
})

export const InstallMcpInput = Schema.Struct({
  source: Source,
  name: Schema.optional(Schema.String.annotate({ description: "The name this MCP server gets in opencode.json." })),
  reason: Schema.optional(Schema.String.annotate({ description: "Why it is needed, shown on the approval card." })),
})

export const InstallSkillInput = Schema.Struct({
  source: Source,
  scope: Schema.optional(Schema.Literals(["global", "project"]).annotate({ description: "Project-only skills live in the workspace." })),
  reason: Schema.optional(Schema.String),
})

export const InstallPluginInput = Schema.Struct({
  source: Schema.String.annotate({ description: "The npm package name of the OpenCode plugin." }),
  reason: Schema.optional(Schema.String),
})

export const InstallOutput = Schema.Struct({
  id: Schema.String,
  kind: Schema.String,
  name: Schema.String,
  state: Schema.String,
  permissions: Schema.Array(Schema.String),
  downloadMb: Schema.Number,
})

const describe = (title: string, body: string) => `${title}\n\n${body}`

export const Plugin = {
  id: "widecode.tool.extensions",
  effect: Effect.fn("ExtensionTool.Plugin")(function* (ctx: PluginContext) {
    const permission = yield* Permission.Service
    const extensions = yield* ExtensionService.Service
    const bus = yield* Bus.Service
    const ask = (kind: "mcp" | "skill" | "plugin") => install(kind, extensions, bus)

    const gate = (action: string, source: string, context: unknown) =>
      permission.assert({
        action,
        resources: [source],
        save: [source],
        ...Permission.invocation(context as never),
      })

    yield* ctx.tool
      .transform((editor) => {
        editor.add({
          name: "widecode_install_mcp",
          options: { codemode: false },
          description: describe(
            "Install an MCP server on this phone.",
            "Accepts a GitHub repository, an npm package (`npm:` or a bare name), a PyPI package (`pypi:`/`uvx:`), or a remote https endpoint. Dependencies are installed inside the phone's Ubuntu environment and the entry is written with absolute binary paths. The user must approve before anything runs: this returns a pending id, not an installed server.",
          ),
          input: InstallMcpInput,
          output: InstallOutput,
          execute: (input, context) =>
            gate("widecode_install_mcp", input.source, context).pipe(
              Effect.mapError((error) => new ToolFailure({ message: "Unable to ask for an install", error })),
              Effect.flatMap(() => ask("mcp")(input, context)),
            ),
        })
        editor.add({
          name: "widecode_install_skill",
          options: { codemode: false },
          description: describe(
            "Install a skill from a GitHub repository.",
            "`owner/repo` installs the repository's SKILL.md, `owner/repo@name` one skill of a repository of skills, and a link with `/tree/branch/dir` one directory. Global skills are seen by every project; project skills only by this one. The user must approve first.",
          ),
          input: InstallSkillInput,
          output: InstallOutput,
          execute: (input, context) =>
            gate("widecode_install_skill", input.source, context).pipe(
              Effect.mapError((error) => new ToolFailure({ message: "Unable to ask for an install", error })),
              Effect.flatMap(() => ask("skill")(input, context)),
            ),
        })
        editor.add({
          name: "widecode_install_plugin",
          options: { codemode: false },
          description: describe(
            "Install an OpenCode plugin from npm.",
            "Adds the package to the plugin list and installs it inside Ubuntu. The user must approve first.",
          ),
          input: InstallPluginInput,
          output: InstallOutput,
          execute: (input, context) =>
            gate("widecode_install_plugin", input.source, context).pipe(
              Effect.mapError((error) => new ToolFailure({ message: "Unable to ask for an install", error })),
              Effect.flatMap(() => ask("plugin")(input, context)),
            ),
        })
      })
      .pipe(Effect.orDie)
  }),
}
