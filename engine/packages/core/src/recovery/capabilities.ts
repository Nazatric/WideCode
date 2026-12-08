export * as RecoveryCapabilities from "./capabilities.js"

import type { SessionRunnerModel } from "../session/runner/model.js"
import type { ModelCapability } from "./fallback.js"

/**
 * Describes a resolved model in the terms the fallback resolver gates on.
 *
 * The resolver skips a target whose capabilities it does not know, so a step that runs out of attempts needs someone to
 * answer for the chain's models. The runner can resolve them from the catalog, which is cheaper and fresher than a
 * registry filled at boot: a model that was just added, or whose credential just appeared, is usable immediately.
 *
 * `local` stays false: a resolved model carries no marker for "served from this device", so claiming one would make the
 * offline preference pick a hosted model. A provider that is genuinely loopback should answer through its own
 * capability record.
 */
export const describe = (model: SessionRunnerModel.Resolved): ModelCapability => ({
  tools: model.capabilities.tools,
  modalities: (["text", "image", "pdf", "audio", "video"] as const).filter((modality) =>
    model.capabilities.input.includes(modality),
  ),
  contextLimit: model.limit.context,
  local: false,
})
