import { afterEach, describe, expect, it } from "bun:test"
import path from "path"
import { Effect } from "effect"
import { AppNodeBuilder } from "@opencode/core/effect/app-node-builder"
import { ExternalAccess } from "@opencode/core/external-access"
import { FileAccess } from "@opencode/core/file-access"
import { Global } from "@opencode/util/global"
import { Location } from "@opencode/core/location"
import { Permission } from "@opencode/core/permission"
import { Session } from "@opencode/core/session"
import { Tool } from "@opencode/core/tool"
import { LayerNode } from "@opencode/util/effect/layer-node"
import { tempGlobalLayer } from "./fixture/global"
import { tempLocationLayer } from "./fixture/location"
import { it as effectIt } from "./lib/effect"
import { permissionLayer } from "./lib/permission"
import { toolIdentity } from "./lib/tool"

const invocation = {
  ...toolIdentity,
  sessionID: Session.ID.make("ses_external_access"),
  id: Tool.CallID.make("call-external"),
}

/** An external path: anything outside the temporary location, which is what `/etc/hostname` is in a test. */
const outside = "/etc/hostname"

function access(requests: Permission.AssertInput[]) {
  return Effect.provide(
    AppNodeBuilder.build(LayerNode.group([FileAccess.node, Location.node]), [
      Location.node.replace(tempLocationLayer),
      Permission.node.replace(
        permissionLayer({
          assert: (input) =>
            Effect.gen(function* () {
              requests.push(input)
            }),
        }),
      ),
      Global.node.replace(tempGlobalLayer),
    ]),
  )
}

describe("ExternalAccess", () => {
  afterEach(() => { delete process.env[ExternalAccess.ENV] })

  it("treats an unset or unknown value as the narrow mode, never the wide one", () => {
    delete process.env[ExternalAccess.ENV]
    expect(ExternalAccess.current()).toBeUndefined()
    process.env[ExternalAccess.ENV] = "everything"
    expect(ExternalAccess.current()).toBe("workspace")
    process.env[ExternalAccess.ENV] = "read"
    expect(ExternalAccess.current()).toBe("read")
  })

  it("lets a read through in Read & copy but makes every write ask again", () => {
    expect(ExternalAccess.decide("read", "read")).toBe("allow")
    expect(ExternalAccess.decide("read", "write")).toBe("ask-every-time")
  })

  it("refuses everything on a workspace-only phone, and nothing when no mode was set", () => {
    expect(ExternalAccess.decide("workspace", "read")).toBe("deny")
    expect(ExternalAccess.decide("workspace", "write")).toBe("deny")
    expect(ExternalAccess.decide(undefined, "write")).toBe("legacy")
  })

  it("allows both under Full, and says where the switch is when it refuses", () => {
    expect(ExternalAccess.decide("full", "read")).toBe("allow")
    expect(ExternalAccess.decide("full", "write")).toBe("allow")
    expect(ExternalAccess.refusal("workspace")).toContain("Settings → Phone files")
    expect(ExternalAccess.refusal("read")).toContain("Read & copy")
  })
})

describe("FileAccess and the phone's mode", () => {
  afterEach(() => { delete process.env[ExternalAccess.ENV] })

  effectIt.live("a workspace-only phone refuses an external read without showing a card", () => {
    process.env[ExternalAccess.ENV] = "workspace"
    const requests: Permission.AssertInput[] = []
    return Effect.gen(function* () {
      const failure = yield* Effect.flip(
        Effect.gen(function* () {
          const service = yield* FileAccess.Service
          yield* service.authorizeRead(outside, invocation)
        }),
      )
      expect(failure._tag).toBe("Permission.BlockedError")
      // No Allow/Deny card was ever shown: the answer was decided before a person was asked.
      expect(requests).toEqual([])
      if (failure._tag === "Permission.BlockedError") expect(failure.message).toContain("Settings → Phone files")
    }).pipe(access(requests))
  })

  effectIt.live("Read & copy reads an external file without asking", () => {
    process.env[ExternalAccess.ENV] = "read"
    const requests: Permission.AssertInput[] = []
    return Effect.gen(function* () {
      const service = yield* FileAccess.Service
      const target = yield* service.authorizeRead(outside, invocation)
      expect(path.isAbsolute(target.absolute)).toBe(true)
      // The file's own read rule is still asserted; the directory card is not.
      expect(requests.map((request) => request.action)).toEqual(["read"])
    }).pipe(access(requests))
  })

  effectIt.live("Full access skips the directory card too", () => {
    process.env[ExternalAccess.ENV] = "full"
    const requests: Permission.AssertInput[] = []
    return Effect.gen(function* () {
      const service = yield* FileAccess.Service
      const target = yield* service.resolve({ path: outside, kind: "file" })
      yield* service.authorizeExternal([target], invocation)
      expect(requests).toEqual([])
    }).pipe(access(requests))
  })

  effectIt.live("with no mode set, an external directory still asks before it is used", () => {
    delete process.env[ExternalAccess.ENV]
    const requests: Permission.AssertInput[] = []
    return Effect.gen(function* () {
      const service = yield* FileAccess.Service
      const target = yield* service.resolve({ path: outside, kind: "file" })
      yield* service.authorizeExternal([target], invocation)
      expect(requests.map((request) => request.action)).toContain("external_directory")
    }).pipe(access(requests))
  })
})
