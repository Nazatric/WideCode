import { Effect } from "effect"

// Bounded by elapsed real time rather than attempts, so a busy machine still fits. Sleeps on a real timer, so it
// also works under TestClock.
export const eventually = <A, E, R>(
  effect: Effect.Effect<A, E, R>,
  predicate: (value: A) => boolean,
): Effect.Effect<A, E | Error, R> =>
  Effect.gen(function* () {
    const deadline = Date.now() + 10_000
    let last: A | undefined
    let observed = false
    while (true) {
      const value = yield* effect
      last = value
      observed = true
      if (predicate(value)) return value
      if (Date.now() > deadline) {
        // The last value is part of the failure: "timed out" alone says nothing about what the system was doing, and a
        // red CI run is the worst place to be missing that.
        const detail = observed ? `; last value: ${describe(last)}` : ""
        return yield* Effect.fail(new Error(`Timed out waiting for value${detail}`))
      }
      yield* Effect.promise(() => Bun.sleep(1))
    }
  })

export const waitUntil = <E, R>(condition: Effect.Effect<boolean, E, R>) =>
  eventually(condition, (ready) => ready).pipe(Effect.asVoid)

/** A short, safe rendering of whatever the polled effect last returned. */
export const describe = (value: unknown): string => {
  try {
    const text = typeof value === "string" ? value : JSON.stringify(value)
    if (text === undefined) return String(value)
    return text.length > 400 ? `${text.slice(0, 400)}…` : text
  } catch {
    return String(value)
  }
}
