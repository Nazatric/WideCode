export * as RecoveryObserver from "./observer.js"

import { Context, Effect, Layer, Option, Stream } from "effect"
import type { RecoveryEvent } from "@opencode/plugin/effect/recovery"
import type { Event } from "@opencode/schema/event"
import { Recovery } from "@opencode/schema/recovery"
import { makeGlobalNode } from "@opencode/util/effect/app-node"
import { Bus } from "../bus.js"
import { LocationServiceMap } from "../location-service-map.js"
import { PluginHooks } from "../plugin/hooks.js"

/**
 * Hands every `recovery.*` event to the `recovery.onEvent` plugin hooks of the Location it belongs to.
 *
 * The engine publishes those events from a global node, where the Location's plugins are not reachable; the hooks live
 * with the Location, so this watcher borrows it instead. It never boots a Location just to tell it about an event: a
 * Location that is not running has no plugins loaded and nothing to hear. Like every recovery hook, this one is
 * advisory — a hook that throws is logged and the stream keeps running, so a broken plugin cannot stall recovery.
 */

type Published = Event.Payload<(typeof Recovery.Event.Definitions)[number]>

/** Only the fields the hook declares are forwarded; `attempt` and `wakeAtMs` are the bus event's own business. */
const observed = (event: Published): RecoveryEvent => {
  const data = event.data as Record<string, unknown>
  return {
    type: event.type,
    ...(typeof data.sessionID === "string" ? { sessionID: data.sessionID } : {}),
    ...(typeof data.stepID === "string" ? { stepID: data.stepID } : {}),
    ...(typeof data.target === "object" && data.target !== null ? { target: data.target as Recovery.Target } : {}),
    ...(typeof data.failureClass === "string"
      ? { failureClass: data.failureClass as Recovery.FailureClass }
      : {}),
    ...(typeof data.message === "string" ? { message: data.message } : {}),
  }
}

const layer = Layer.effectDiscard(
  Effect.gen(function* () {
    const bus = yield* Bus.Service
    const locations = yield* LocationServiceMap.Service

    const forward = (event: Published) => {
      const ref = event.location
      // Publish happens from whatever context took the decision; without a Location there are no plugins to ask.
      if (ref === undefined) return Effect.void
      return locations.contextEffectOption(ref).pipe(
        Effect.flatMap(
          Option.match({
            onNone: () => Effect.void,
            onSome: (services) => {
              const hooks = Context.get(services, PluginHooks.Service)
              return hooks.has("recovery", "onEvent").pipe(
                Effect.flatMap((present) => (present ? hooks.trigger("recovery", "onEvent", observed(event)) : Effect.void)),
              )
            },
          }),
        ),
        Effect.scoped,
        Effect.ignoreCause({ log: "Warn", message: "Failed to observe a recovery event" }),
      )
    }

    yield* bus.subscribe(Recovery.Event.Definitions).pipe(
      Stream.runForEach(forward),
      Effect.forkScoped({ startImmediately: true }),
    )
  }),
)

export const node = makeGlobalNode({
  name: "recovery-observer",
  layer,
  deps: [Bus.node, LocationServiceMap.node],
})
