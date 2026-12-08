import { describe, expect } from "bun:test"
import { Context, Duration, Effect, Layer, Ref } from "effect"
import { Bus } from "@opencode/core/bus"
import type { Instance } from "@opencode/core/instance"
import { Location } from "@opencode/core/location"
import { LocationServiceMap } from "@opencode/core/location-service-map"
import { PluginHooks } from "@opencode/core/plugin/hooks"
import { RecoveryObserver } from "@opencode/core/recovery/observer"
import type { RecoveryEvent } from "@opencode/plugin/effect/recovery"
import { AbsolutePath } from "@opencode/schema/schema"
import { Recovery } from "@opencode/schema/recovery"
import { LayerNode } from "@opencode/util/effect/layer-node"
import { location } from "../fixture/location.js"
import { makeLocationServiceMap } from "../fixture/location-service-map.js"
import { testEffect } from "../lib/effect.js"
import { waitUntil } from "../lib/eventually.js"

const running = Location.Ref.make({ directory: AbsolutePath.make("/tmp/recovery-observer") })
const background = Location.Ref.make({ directory: AbsolutePath.make("/tmp/recovery-observer-idle") })

/** The event carries the Location of the context that published it, so a publish here reaches only `running`. */
const at = (ref: Location.Ref) => Effect.provideService(Location.Service, Location.Service.of(location(ref)))

const nodes = LayerNode.group([RecoveryObserver.node, Bus.node, LocationServiceMap.node])
const it = testEffect(
  LayerNode.compile(nodes, {
    replacements: [
      // Each Location has only its plugin hooks, kept until invalidated like in production.
      LocationServiceMap.node.replace(
        Layer.effect(
          LocationServiceMap.Service,
          makeLocationServiceMap(
            () =>
              LayerNode.compile(PluginHooks.node) as unknown as Layer.Layer<Instance.Services, Instance.Error>,
            { idleTimeToLive: Duration.infinity },
          ),
        ),
      ),
    ],
  }),
)

const hooksAt = (ref: Location.Ref) =>
  Effect.gen(function* () {
    const locations = yield* LocationServiceMap.Service
    return Context.get(yield* Effect.scoped(locations.contextEffect(ref)), PluginHooks.Service)
  })

describe("recovery observer", () => {
  it.effect("hands a published recovery event to the Location's onEvent hook", () =>
    Effect.gen(function* () {
      const bus = yield* Bus.Service
      const hooks = yield* hooksAt(running)
      const seen = yield* Ref.make<ReadonlyArray<RecoveryEvent>>([])
      yield* hooks.register("recovery", "onEvent", (event) => Ref.update(seen, (current) => [...current, event]))

      yield* bus
        .publish(Recovery.Event.Exhausted, {
          sessionID: "ses_1",
          stepID: "step_1",
          target: { providerID: "anthropic", modelID: "claude" },
          failureClass: "PROVIDER_OUTAGE",
          message: "every target is cooling down",
        })
        .pipe(at(running))

      yield* waitUntil(Effect.map(Ref.get(seen), (events) => events.length === 1))
      const [event] = yield* Ref.get(seen)
      expect(event.type).toBe("recovery.exhausted")
      expect(event.sessionID).toBe("ses_1")
      expect(event.stepID).toBe("step_1")
      expect(event.target).toEqual({ providerID: "anthropic", modelID: "claude" })
      expect(event.failureClass).toBe("PROVIDER_OUTAGE")
      expect(event.message).toBe("every target is cooling down")
      // The bus event's own bookkeeping is not part of the hook's contract.
      expect(event).not.toHaveProperty("attempt")
      expect(event).not.toHaveProperty("wakeAtMs")
    }),
  )

  it.effect("keeps observing after a hook throws", () =>
    Effect.gen(function* () {
      const bus = yield* Bus.Service
      const hooks = yield* hooksAt(running)
      const seen = yield* Ref.make<ReadonlyArray<string>>([])
      yield* hooks.register("recovery", "onEvent", (event) =>
        Effect.gen(function* () {
          yield* Ref.update(seen, (current) => [...current, event.type])
          if (event.type === "recovery.paused_offline") throw new Error("plugin bug")
        }),
      )

      yield* bus
        .publish(Recovery.Event.PausedOffline, { sessionID: "ses_2", message: "offline" })
        .pipe(at(running))
      yield* bus
        .publish(Recovery.Event.Resolved, { sessionID: "ses_2", attempt: 1 })
        .pipe(at(running))

      yield* waitUntil(Effect.map(Ref.get(seen), (types) => types.length === 2))
      expect(yield* Ref.get(seen)).toEqual(["recovery.paused_offline", "recovery.resolved"])
    }),
  )

  it.effect("does not wake a Location for an event published outside one", () =>
    Effect.gen(function* () {
      const bus = yield* Bus.Service
      const locations = yield* LocationServiceMap.Service

      // A plugin on an idle Location would see this if the observer booted Locations to deliver to them.
      yield* bus.publish(Recovery.Event.AuthRequired, { sessionID: "ses_3", failureClass: "AUTH_TERMINAL" })

      expect(yield* locations.has(background)).toBe(false)
      expect(yield* Effect.map(locations.keys, (keys) => keys.length)).toBe(0)
    }),
  )
})
