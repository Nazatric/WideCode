import { describe, expect, test } from "bun:test"
import { ExtensionPersist } from "@opencode/core/extensions/persist"

describe("ExtensionPersist.stripComments", () => {
  // The whole reason this is a scanner and not a regex: a URL contains "//", and a config full of URLs is normal.
  test("leaves a URL alone", () => {
    const text = '{ "url": "http://127.0.0.1:41337/mcp" }'
    expect(ExtensionPersist.stripComments(text)).toBe(text)
  })

  test("removes line and block comments, and keeps the newlines that keep line numbers usable", () => {
    const text = `{
  // which provider
  "mcp": {},
  /* nothing
     here */
  "theme": "dark"
}`
    const stripped = ExtensionPersist.stripComments(text)
    expect(stripped).not.toContain("which provider")
    expect(stripped).not.toContain("nothing")
    expect(JSON.parse(stripped)).toEqual({ mcp: {}, theme: "dark" })
  })

  test("keeps a lone slash, which some values carry", () => {
    expect(ExtensionPersist.stripComments('{ "path": "/root/chats" }')).toBe('{ "path": "/root/chats" }')
  })
})

describe("ExtensionPersist.parseDocument", () => {
  test("an empty or missing file is an empty document", () => {
    expect(ExtensionPersist.parseDocument(undefined)).toEqual({ type: "document", info: {} })
    expect(ExtensionPersist.parseDocument("   \n")).toEqual({ type: "document", info: {} })
  })

  test("tolerates the trailing commas a person writes by hand", () => {
    expect(ExtensionPersist.parseDocument('{ "theme": "dark", }')).toEqual({ type: "document", info: { theme: "dark" } })
  })

  test("a broken file says so, and is not turned into {}", () => {
    const parsed = ExtensionPersist.parseDocument('{ "theme": ')
    expect(parsed.type).toBe("unreadable")
  })

  test("an array is not a config document", () => {
    expect(ExtensionPersist.parseDocument("[1,2]").type).toBe("unreadable")
  })
})

describe("ExtensionPersist.withEntry / withoutEntry", () => {
  const config = { type: "remote", url: "https://mcp.example.com/mcp" } as const

  test("adds one entry and leaves every other key where it was", () => {
    const info = { theme: "dark", mcp: { phone: { type: "remote", url: "http://127.0.0.1:41337/mcp" } } }
    expect(ExtensionPersist.withEntry(info, "context7", config)).toEqual({
      theme: "dark",
      mcp: { phone: { type: "remote", url: "http://127.0.0.1:41337/mcp" }, context7: config },
    })
  })

  test("a document with no mcp block gets one", () => {
    expect(ExtensionPersist.withEntry({ theme: "dark" }, "context7", config)).toEqual({
      theme: "dark",
      mcp: { context7: config },
    })
  })

  test("removing an entry keeps its siblings, and drops an mcp block that would be empty", () => {
    expect(ExtensionPersist.withoutEntry({ mcp: { a: config, b: config } }, "a")).toEqual({ mcp: { b: config } })
    expect(ExtensionPersist.withoutEntry({ mcp: { a: config } }, "a")).toEqual({})
  })

  test("removing from a document that never had one changes nothing", () => {
    expect(ExtensionPersist.withoutEntry({ theme: "dark" }, "a")).toEqual({ theme: "dark" })
  })
})

describe("ExtensionPersist.withEnabled", () => {
  const config = { type: "remote", url: "https://mcp.example.com/mcp" } as const

  test("switching off writes the flag the engine actually reads", () => {
    expect(ExtensionPersist.withEnabled({ mcp: { a: config } }, "a", false)).toEqual({
      mcp: { a: { ...config, disabled: true } },
    })
  })

  test("switching back on removes the flag rather than writing false", () => {
    expect(ExtensionPersist.withEnabled({ mcp: { a: { ...config, disabled: true } } }, "a", true)).toEqual({
      mcp: { a: config },
    })
  })

  test("a name the document does not have changes nothing", () => {
    const info = { mcp: { a: config } }
    expect(ExtensionPersist.withEnabled(info, "b", false)).toEqual(info)
  })
})
