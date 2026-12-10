export * as ExtensionRuntime from "./runtime.js"

/**
 * The runtimes an extension can need, and how WideCode installs them inside the PRoot Ubuntu rootfs.
 *
 * Every command here is absolute. A phone launches the engine from a background service, from a notification, or
 * from a fresh boot where `PATH` is not what a login shell would give it; a relative `npx` in an MCP entry is the
 * difference between a tool that works and `spawn ENOENT` a day later.
 */
export type Requirement =
  | "node"
  | "python"
  | "jdk"
  | "ghidra"
  | "radare2"
  | "jadx"
  | "apktool"
  | "binwalk"
  | "sqlite"
  | "tshark"
  | "chromium"
  | "git"

/** Where each binary lives inside the Ubuntu rootfs that PRoot serves. */
export const BIN = {
  node: "/usr/bin/node",
  npm: "/usr/bin/npm",
  npx: "/usr/bin/npx",
  python3: "/usr/bin/python3",
  pip3: "/usr/bin/pip3",
  uv: "/root/.local/bin/uv",
  uvx: "/root/.local/bin/uvx",
  java: "/usr/bin/java",
  r2: "/usr/bin/r2",
  radare2: "/usr/bin/radare2",
  jadx: "/opt/jadx/bin/jadx",
  apktool: "/usr/local/bin/apktool",
  binwalk: "/usr/local/bin/binwalk",
  sqlite3: "/usr/bin/sqlite3",
  tshark: "/usr/bin/tshark",
  git: "/usr/bin/git",
  chromium: "/root/.cache/ms-playwright",
  ghidra: "/opt/ghidra/support/analyzeHeadless",
} as const

/** One installable step: what it is, the command that does it, and the file that proves it worked. */
export interface Step {
  readonly id: string
  readonly label: string
  /** argv, never a shell string: the runner does not have to quote anything. */
  readonly command: ReadonlyArray<string>
  /** The absolute path that exists once the step succeeded. */
  readonly verify: string
  readonly sizeHintMb: number
  readonly heavy: boolean
}

const apt = (packages: ReadonlyArray<string>): ReadonlyArray<string> => [
  "/usr/bin/env",
  "apt-get",
  "install",
  "-y",
  "--no-install-recommends",
  ...packages,
]

const steps: Record<Requirement, Step> = {
  node: {
    id: "node",
    label: "Node.js and npm",
    command: apt(["nodejs", "npm"]),
    verify: BIN.npx,
    sizeHintMb: 60,
    heavy: false,
  },
  python: {
    id: "python",
    label: "Python and uv",
    // uv is the reason uvx works without a compiler: it fetches wheels and never builds from source on the phone
    command: ["/usr/bin/env", "sh", "-c", "apt-get install -y --no-install-recommends python3 python3-venv curl && curl -LsSf https://astral.sh/uv/install.sh | sh"],
    verify: BIN.uvx,
    sizeHintMb: 45,
    heavy: false,
  },
  jdk: {
    id: "jdk",
    label: "OpenJDK 21 (headless)",
    command: apt(["openjdk-21-jre-headless"]),
    verify: BIN.java,
    sizeHintMb: 180,
    heavy: true,
  },
  ghidra: {
    id: "ghidra",
    label: "Ghidra (headless)",
    command: [
      "/usr/bin/env",
      "sh",
      "-c",
      "curl -L -o /tmp/ghidra.zip https://github.com/NationalSecurityAgency/ghidra/releases/latest/download/ghidra_public.zip && unzip -q /tmp/ghidra.zip -d /opt && ln -sfn /opt/ghidra_* /opt/ghidra && rm /tmp/ghidra.zip",
    ],
    verify: BIN.ghidra,
    sizeHintMb: 420,
    heavy: true,
  },
  radare2: {
    id: "radare2",
    label: "radare2",
    command: apt(["radare2"]),
    verify: BIN.r2,
    sizeHintMb: 25,
    heavy: false,
  },
  jadx: {
    id: "jadx",
    label: "jadx",
    command: ["/usr/bin/env", "sh", "-c", "apt-get install -y --no-install-recommends unzip && curl -L -o /tmp/jadx.zip https://github.com/skylot/jadx/releases/latest/download/jadx-latest.zip && unzip -q /tmp/jadx.zip -d /opt/jadx && rm /tmp/jadx.zip"],
    verify: BIN.jadx,
    sizeHintMb: 40,
    heavy: false,
  },
  apktool: {
    id: "apktool",
    label: "apktool",
    command: apt(["apktool"]),
    verify: BIN.apktool,
    sizeHintMb: 15,
    heavy: false,
  },
  binwalk: {
    id: "binwalk",
    label: "binwalk",
    command: ["/usr/bin/env", "sh", "-c", "apt-get install -y --no-install-recommends binwalk || pip3 install --break-system-packages binwalk"],
    verify: BIN.binwalk,
    sizeHintMb: 20,
    heavy: false,
  },
  sqlite: {
    id: "sqlite",
    label: "SQLite",
    command: apt(["sqlite3"]),
    verify: BIN.sqlite3,
    sizeHintMb: 3,
    heavy: false,
  },
  tshark: {
    id: "tshark",
    label: "tshark",
    command: ["/usr/bin/env", "sh", "-c", "echo wireshark-common wireshark-common/install-setuid boolean false | debconf-set-selections && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends tshark"],
    verify: BIN.tshark,
    sizeHintMb: 90,
    heavy: true,
  },
  chromium: {
    id: "chromium",
    label: "Chromium for Playwright",
    // Playwright's own download, not apt: Ubuntu arm64 serves chromium only as a snap, and snapd does not run here
    command: [
      "/usr/bin/env",
      "sh",
      "-c",
      "PLAYWRIGHT_BROWSERS_PATH=/root/.cache/ms-playwright /usr/bin/npx -y playwright@1 install chromium",
    ],
    verify: BIN.chromium,
    sizeHintMb: 170,
    heavy: true,
  },
  git: {
    id: "git",
    label: "git",
    command: apt(["git"]),
    verify: BIN.git,
    sizeHintMb: 12,
    heavy: false,
  },
}

/** The longest chain that can run in front of an MCP: a GhidraMCP install needs Java before Ghidra. */
const order: ReadonlyArray<Requirement> = [
  "git",
  "node",
  "python",
  "jdk",
  "ghidra",
  "radare2",
  "jadx",
  "apktool",
  "binwalk",
  "sqlite",
  "tshark",
  "chromium",
]

/** The steps for a set of requirements, in dependency order, without duplicates. */
export function provision(needs: ReadonlyArray<Requirement>): ReadonlyArray<Step> {
  const wanted = new Set(needs)
  // Ghidra and jadx are Java programs: asking for one and not the other would fail at first use
  if (wanted.has("ghidra")) wanted.add("jdk")
  if (wanted.has("jadx")) wanted.add("jdk")
  if (wanted.has("python") && (wanted.has("binwalk") || wanted.has("ghidra"))) wanted.add("python")
  return order.filter((need) => wanted.has(need)).map((need) => steps[need])
}

/** Total download size of a plan, for the confirm sheet on the phone. */
export function estimateMb(plan: ReadonlyArray<Step>): number {
  return plan.reduce((sum, step) => sum + step.sizeHintMb, 0)
}

export function isHeavy(plan: ReadonlyArray<Step>): boolean {
  return plan.some((step) => step.heavy)
}

/** Human label for a plan, shown while it runs. */
export function summary(plan: ReadonlyArray<Step>): string {
  if (plan.length === 0) return "Nothing to install"
  return `${plan.length} ${plan.length === 1 ? "package" : "packages"} · about ${estimateMb(plan)} MB`
}
