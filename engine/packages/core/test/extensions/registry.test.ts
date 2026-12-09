import { describe, expect, test } from "bun:test"
import { Extensions } from "@opencode/core/extensions/index"

const payload = {
  servers: [
    {
      server: {
        name: "io.github.morluto/rea",
        title: "REA",
        description: "Reverse engineer anything",
        version: "0.9.1",
        repository: { url: "https://github.com/morluto/rea", source: "github" },
        packages: [{ registryType: "npm", identifier: "rea-agents", version: "0.9.1", transport: { type: "stdio" } }],
      },
      _meta: { "io.modelcontextprotocol.registry/official": { isLatest: true } },
    },
    {
      server: {
        name: "com.example/remote",
        description: "A hosted server",
        version: "1.0.0",
        remotes: [{ type: "streamable-http", url: "https://mcp.example.com/mcp" }],
      },
    },
    {
      server: {
        name: "com.example/image",
        description: "An OCI image only",
        version: "2.0.0",
        packages: [{ registryType: "oci", identifier: "ghcr.io/example/mcp" }],
      },
    },
  ],
  metadata: { nextCursor: "page-2", count: 3 },
}

const respond = (body: unknown, status = 200) => async () => ({
  ok: status >= 200 && status < 300,
  status,
  json: async () => body,
})

describe("Extensions.Registry", () => {
  test("reads the registry's nested records and its cursor", async () => {
    const page = await new Extensions.Registry.Client(respond(payload)).search({ query: "reverse" })
    expect(page.count).toBe(3)
    expect(page.next).toBe("page-2")
    expect(page.servers[0]).toMatchObject({
      name: "io.github.morluto/rea",
      title: "REA",
      version: "0.9.1",
      repository: "https://github.com/morluto/rea",
    })
    expect(page.servers[0]?.packages).toEqual([{ registryType: "npm", identifier: "rea-agents", version: "0.9.1" }])
    expect(page.servers[1]?.remotes).toEqual([{ type: "streamable-http", url: "https://mcp.example.com/mcp" }])
  })

  test("still reads a flat record, which older responses used", () => {
    const page = Extensions.Registry.parsePage([{ name: "io.github.x/y", description: "flat", version: "1", packages: [{ registryType: "pypi", identifier: "x" }] }])
    expect(page.servers[0]?.name).toBe("io.github.x/y")
    expect(page.servers[0]?.packages[0]?.registryType).toBe("pypi")
    expect(page.next).toBeUndefined()
  })

  test("picks the source that will actually run on a phone", () => {
    const page = Extensions.Registry.parsePage(payload)
    const [rea, remote, image] = page.servers
    // npm beats the repository, because the published package is what npx can fetch
    expect(Extensions.Registry.sourceOf(rea!)).toMatchObject({ kind: "npm", name: "rea-agents" })
    expect(Extensions.Registry.sourceOf(remote!)).toMatchObject({ kind: "remote", url: "https://mcp.example.com/mcp" })
    expect(Extensions.Registry.sourceOf(image!)).toBeUndefined()
    expect(Extensions.Registry.unsupported(image!)).toContain("x86 container")
    expect(Extensions.Registry.unsupported(remote!)).toBeUndefined()
    expect(Extensions.Registry.requirementsOf(rea!)).toEqual(["node"])
  })

  test("asks the registry for a page with the search and the cursor", async () => {
    const urls: string[] = []
    const client = new Extensions.Registry.Client(async (url: string) => {
      urls.push(url)
      return { ok: true, status: 200, json: async () => ({ servers: [] }) }
    })
    const page = await client.search({ query: "browser", cursor: "abc", limit: 500 })
    expect(page.servers).toEqual([])
    const url = new URL(urls[0]!)
    expect(url.origin).toBe("https://registry.modelcontextprotocol.io")
    expect(url.pathname).toBe("/v0.1/servers")
    expect(url.searchParams.get("search")).toBe("browser")
    expect(url.searchParams.get("cursor")).toBe("abc")
    // a phone asked for a page, not the whole registry
    expect(url.searchParams.get("limit")).toBe("100")
  })

  test("a failure is a status the screen can explain, not an empty list", async () => {
    const client = new Extensions.Registry.Client(async () => ({ ok: false, status: 503, json: async () => ({}) }))
    await expect(client.search({})).rejects.toThrow("503")
    const getter = new Extensions.Registry.Client(async () => ({ ok: false, status: 404, json: async () => ({}) }))
    await expect(getter.get("io.github.x/y")).rejects.toThrow("404")
  })

  test("a single server can be fetched by name", async () => {
    const client = new Extensions.Registry.Client(async (url: string) => {
      expect(url).toContain("io.github.morluto%2Frea")
      return { ok: true, status: 200, json: async () => payload.servers[0] }
    })
    const server = await client.get("io.github.morluto/rea")
    expect(server.title).toBe("REA")
  })
})
