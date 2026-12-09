export * as Extensions from "./index.js"

/**
 * Extensions: the MCP servers, skills and plugins the agent can install on the phone.
 *
 * The pieces are deliberately separate: `source` decides what a string means, `plan` turns a meaning into work,
 * `runtime` knows where the binaries are inside PRoot Ubuntu and how to install them, `catalog` is what ships with the
 * app, and `registry` reads the live Official MCP Registry. Nothing in this module touches a device, a database, or the
 * network by itself, so the Android screen, the HTTP API and an agent tool all make the same decisions.
 */
export * as Catalog from "./catalog.js"
export * as Plan from "./plan.js"
export * as Preview from "./preview.js"
export * as Registry from "./registry.js"
export * as Runtime from "./runtime.js"
export * as Source from "./source.js"
